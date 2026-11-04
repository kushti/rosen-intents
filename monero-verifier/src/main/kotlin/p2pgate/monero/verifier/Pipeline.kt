package p2pgate.monero.verifier

import p2pgate.monero.DealTermsV2
import p2pgate.monero.Hashes
import p2pgate.monero.MoneroAddress
import p2pgate.monero.ProofMessage

/**
 * The verification pipeline (`phase-1-monero-oracle.md` §4.3, registration per
 * §5.2). Rejection codes are stable and machine-readable: `unknown_deal`,
 * `expired`, `bad_proof`, `tx_not_found`, `height_mismatch`, `wrong_amount`,
 * `unconfirmed`, `replay`, `in_flight`.
 *
 * Redaction (§4.7): the full address, the proof and the txid never enter a log
 * line or a result payload — only `dealId`, statuses and counts.
 */
class Pipeline(
    private val config: Config,
    private val store: WatchStore,
    private val daemon: MoneroDaemonRpc,
    private val wallet: MoneroWalletRpc,
    private val poster: Poster,
    private val log: EventLog,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    // ---------------------------------------------------------------- outcomes

    sealed interface RegisterResult {
        class Registered(val dealId: String) : RegisterResult
        class Conflict(val dealId: String) : RegisterResult

        /** HTTP 422; [field] is the request field that failed validation. */
        class Invalid(val field: String, val message: String) : RegisterResult
    }

    sealed interface AttestOutcome {
        /** HTTP 200. */
        class Posted(val dealId: String, val boxId: String) : AttestOutcome

        /** HTTP 202 — payment seen but below the confirmation rule. */
        class Pending(val dealId: String, val confirmations: Long, val required: Int) : AttestOutcome

        /** HTTP [httpStatus] with machine-readable [reason]. */
        class Rejected(
            val reason: String,
            val httpStatus: Int,
            val confirmations: Long? = null,
            val required: Int? = null,
        ) : AttestOutcome
    }

    // ---------------------------------------------------------------- registration (§5.2)

    /**
     * Validates and registers a watch entry. [dealTermsV2Hex] is the 140-byte
     * v2 serialization as hex; [amountPiconero] a decimal string (u64 fields
     * are decimal strings in JSON, never numbers).
     */
    fun register(
        dealTermsV2Hex: String,
        address: String,
        amountPiconero: String,
        expiresAt: Long,
        minConfirmations: Int?,
    ): RegisterResult {
        // The address decodes first; the decoded info (network, kind, bytes)
        // feeds every later check. The address string itself is never logged.
        val info = try {
            MoneroAddress.decodeAddress(address)
        } catch (e: IllegalArgumentException) {
            return RegisterResult.Invalid("address", "undecodable: ${e.message}")
        }
        if (info.kind == p2pgate.monero.AddressKind.INTEGRATED) {
            return RegisterResult.Invalid("address", "integrated addresses are rejected")
        }
        if (info.network != config.moneroNetwork) {
            return RegisterResult.Invalid("address", "wrong network (expected ${config.moneroNetwork})")
        }

        val amount = amountPiconero.toULongOrNull()
            ?: return RegisterResult.Invalid("amountPiconero", "not an unsigned 64-bit decimal")

        val termsBytes = try {
            hexToBytes(dealTermsV2Hex)
        } catch (e: IllegalArgumentException) {
            return RegisterResult.Invalid("dealTermsV2", "not valid hex: ${e.message}")
        }
        val terms = try {
            DealTermsV2.decode(termsBytes)
        } catch (e: IllegalArgumentException) {
            return RegisterResult.Invalid("dealTermsV2", e.message ?: "malformed deal terms")
        }

        if (!terms.validateRecipient(info)) {
            return RegisterResult.Invalid("recipientHash", "recipientHash does not match address/nonce/amount")
        }
        if (amount != terms.amount) {
            return RegisterResult.Invalid("amountPiconero", "amountPiconero does not match the deal terms amount")
        }
        val nowSec = clock() / 1000
        if (expiresAt <= nowSec) {
            return RegisterResult.Invalid("expiresAt", "expiresAt is in the past")
        }
        if (expiresAt > terms.quoteExpiry) {
            return RegisterResult.Invalid("expiresAt", "expiresAt outlives the quote expiry")
        }
        val minConf = minConfirmations ?: config.confirmationsDefault
        if (minConf < 1 || minConf > 100) {
            return RegisterResult.Invalid("minConfirmations", "out of range: $minConf")
        }

        val dealId = terms.dealId
        val entry = WatchEntry(
            dealId = dealId.toHex(),
            dealTermsV2 = termsBytes,
            address = address,
            addressBytes = info.bytes,
            recipientHash = terms.recipientHash,
            amountPiconero = amount,
            expiresAt = expiresAt,
            minConfirmations = minConf,
            status = WatchStatus.WATCHING,
            registeredAt = clock(),
        )
        return try {
            store.register(entry)
            log.info("watch registered dealId=${entry.dealId} minConfirmations=$minConf")
            RegisterResult.Registered(entry.dealId)
        } catch (e: WatchConflict) {
            RegisterResult.Conflict(entry.dealId)
        }
    }

    // ---------------------------------------------------------------- attestation (§4.3)

    suspend fun attest(dealId: String, txid: String, proof: String): AttestOutcome {
        // 1. Watch entry exists, is live, and has not expired.
        val entry = store.find(dealId) ?: return reject("unknown_deal", 404, dealId)
        val nowSec = clock() / 1000
        if (entry.status == WatchStatus.EXPIRED || nowSec >= entry.expiresAt) {
            if (entry.status != WatchStatus.EXPIRED) store.update(entry.copy(status = WatchStatus.EXPIRED))
            return reject("expired", 410, dealId)
        }
        when (entry.status) {
            WatchStatus.POSTED -> return reject("replay", 409, dealId)
            WatchStatus.REJECTED -> return reject(entry.rejectReason ?: "bad_proof", 400, dealId)
            WatchStatus.REORGED ->
                return if (entry.attestationBoxId != null) reject("replay", 409, dealId) else reject("expired", 410, dealId)
            WatchStatus.READY -> return post(entry) // retryable after a broadcast failure (§4.5)
            else -> Unit // WATCHING / PROOF_SUBMITTED / CONFIRMING continue below
        }

        // 2. The proof message is recomputed; the caller never supplies it.
        val message = ProofMessage.dealProofMessage(hexToBytes(dealId))

        // 3. The proof must verify Good, out of the pool.
        val proofResult = wallet.checkTxProof(txid, entry.address, message, proof)
        if (!proofResult.good || proofResult.inPool) {
            return reject("bad_proof", 400, dealId)
        }
        store.update(entry.copy(status = WatchStatus.PROOF_SUBMITTED))

        // 4. Transaction identity: the daemon must know this tx under this hash;
        //    the inclusion height is read here, not from the caller.
        val txs = daemon.getTransactions(listOf(txid))
        val daemonTx = txs.firstOrNull() ?: return reject("tx_not_found", 400, dealId)
        if (!daemonTx.txHash.equals(txid, ignoreCase = true)) {
            return reject("height_mismatch", 400, dealId)
        }

        // 5. Amount: exactly amountPiconero in one transaction — no partial
        //    payments, no multi-tx sums.
        if (proofResult.received != entry.amountPiconero) {
            store.update(entry.copy(status = WatchStatus.REJECTED, rejectReason = "wrong_amount"))
            return reject("wrong_amount", 400, dealId)
        }

        // 7. Replay: this txid must not be attached to a different dealId.
        //    (Checked before the confirmation gate so a losing duplicate is
        //    rejected, not parked as CONFIRMING.)
        val txidDeal = store.dealForTxid(txid)
        if (txidDeal != null && txidDeal != dealId) {
            return reject("replay", 409, dealId)
        }

        // 6. Confirmations: currentHeight - inclusionHeight >= minConfirmations.
        val inclusionHeight = daemonTx.blockHeight
        val currentHeight = daemon.getInfo().height
        if (inclusionHeight == null || daemonTx.inPool) {
            return pending(dealId, entry.copy(status = WatchStatus.CONFIRMING, txid = txid, proof = proof), 0)
        }
        // Pin the canonical block hash alongside the height (the reorg watcher
        // compares it, §4.4) whenever the inclusion height is recorded.
        val inclusionBlockHash = daemon.getBlockHeaderByHeight(inclusionHeight).hash
        val confirmations = currentHeight - inclusionHeight
        if (confirmations < entry.minConfirmations) {
            return pending(
                dealId,
                entry.copy(
                    status = WatchStatus.CONFIRMING,
                    txid = txid,
                    proof = proof,
                    inclusionHeight = inclusionHeight,
                    inclusionBlockHash = inclusionBlockHash,
                ),
                confirmations,
            )
        }

        // Confirmed: mark READY and post the attestation.
        val ready = entry.copy(
            status = WatchStatus.READY,
            txid = txid,
            proof = proof,
            inclusionHeight = inclusionHeight,
            inclusionBlockHash = inclusionBlockHash,
        )
        store.update(ready)
        return post(ready)
    }

    private fun pending(dealId: String, entry: WatchEntry, confirmations: Long): AttestOutcome {
        store.update(entry)
        log.info("attestation pending dealId=$dealId confirmations=$confirmations required=${entry.minConfirmations}")
        return AttestOutcome.Pending(dealId, confirmations, entry.minConfirmations)
    }

    private fun post(entry: WatchEntry): AttestOutcome {
        return when (val result = poster.post(hexToBytes(entry.dealId))) {
            is Poster.Posted -> {
                store.update(
                    entry.copy(
                        status = WatchStatus.POSTED,
                        attestationBoxId = result.boxId,
                        postedAt = clock(),
                    ),
                )
                AttestOutcome.Posted(entry.dealId, result.boxId)
            }
            Poster.InFlight -> reject("in_flight", 409, entry.dealId)
            Poster.AlreadyPosted -> reject("replay", 409, entry.dealId)
            is Poster.BroadcastFailed -> reject("broadcast_failed", 502, entry.dealId)
        }
    }

    private fun reject(reason: String, httpStatus: Int, dealId: String): AttestOutcome {
        log.info("attestation rejected dealId=$dealId reason=$reason")
        return AttestOutcome.Rejected(reason, httpStatus)
    }
}
