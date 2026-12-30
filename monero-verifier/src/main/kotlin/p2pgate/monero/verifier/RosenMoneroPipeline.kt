package p2pgate.monero.verifier

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import p2pgate.monero.Event
import p2pgate.monero.MoneroAddress
import p2pgate.monero.Network
import p2pgate.monero.ProofMessage
import p2pgate.rosen.offchain.OperatorResult
import p2pgate.rosen.offchain.PaymentRequest
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenMonero
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.nostr.PaymentStamp

/** One Monero payment of a request: the transaction and the tx proof bound to the deal. */
data class MoneroPaymentProof(val txid: String, val proof: String) {
    override fun toString(): String = "MoneroPaymentProof(redacted)"
}

/**
 * Verifies Monero payments for a deal and asks the operator's signer for a
 * payment stamp. A deal may be paid by 1 to [Event.MAX_SET_PAYMENTS]
 * transactions, sent as one complete set in one request.
 *
 * One payment keeps the 142-byte event and its digest. Two or more use
 * [Event.eventSetBytes]. Nothing is stored until a set passes every check;
 * then the watch is bound to that set and digest, and only that set can be
 * signed for the watch afterwards.
 *
 * Of a transaction's outputs, only those that pay the deal address count:
 * [paidOutputs] finds them from the tx proof. No two of them in a set may
 * share a one-time key, and none may be reserved by another watch for the
 * same address. A binding reserves them only when the payer made the proof
 * (`OutProofV2`): a reservation can then be made only by someone who knows
 * the transaction secret key, so nobody else can take an output's place.
 *
 * That last rule is kept by the store: [RosenWatchStore.bind] judges the
 * stored watch in one atomic step, a signed binding is never rewritten or
 * released, and status changes go through [RosenWatchStore.transition]. On
 * top of that, requests for one deal run one at a time in this process.
 */
class RosenMoneroPipeline(
    private val indexer: RosenIndexer,
    private val store: RosenWatchStore,
    private val daemon: MoneroDaemonRpc,
    private val wallet: MoneroWalletRpc,
    private val signer: RosenPaymentSigner,
    private val network: Network,
    private val defaultConfirmations: Int = 10,
    private val log: EventLog,
    private val paidOutputs: PaidOutputFinder = TxProofOutputs,
) {
    sealed interface RegisterResult {
        data class Registered(val dealId: String) : RegisterResult
        data class Invalid(val field: String) : RegisterResult
        data object Conflict : RegisterResult
    }

    sealed interface AttestOutcome {
        data class Accepted(val stamp: PaymentStamp) : AttestOutcome
        data class Pending(val confirmations: Long, val required: Int) : AttestOutcome

        /** The proofs are good but add up to less than the deal amount. Nothing is stored; a complete set can follow. */
        data class Short(val received: ULong, val required: ULong) : AttestOutcome
        data class Rejected(val reason: String) : AttestOutcome
    }

    sealed interface CollectOutcome {
        data class Accepted(val eventDigest: String, val inclusionHeight: Long, val inclusionBlockHash: String) : CollectOutcome
        data class Pending(val confirmations: Long, val required: Int) : CollectOutcome

        /** The proofs are good but add up to less than the deal amount. Nothing is stored; a complete set can follow. */
        data class Short(val received: ULong, val required: ULong) : CollectOutcome
        data class Rejected(val reason: String) : CollectOutcome
    }

    /** Requests for one deal take the same lock, so each one reads the watch the one before it left. */
    private val dealLocks = Array(64) { Mutex() }

    private fun lockOf(dealId: String): Mutex = dealLocks[Math.floorMod(dealId.hashCode(), dealLocks.size)]

    private sealed interface SetEvaluation {
        class Ready(val payments: List<RosenWatchPayment>, val eventDigest: ByteArray) : SetEvaluation
        class Pending(val confirmations: Long, val required: Int) : SetEvaluation
        class Short(val received: ULong, val required: ULong) : SetEvaluation
        class Rejected(val reason: String) : SetEvaluation
    }

    fun register(
        encodedTerms: ByteArray,
        address: String,
        reportKind: Int,
        expiresAt: Long,
        minConfirmations: Int?,
        now: Long,
    ): RegisterResult {
        val info = runCatching { MoneroAddress.decodeAddress(address) }.getOrElse { return RegisterResult.Invalid("address") }
        if (info.network != network || info.kind == p2pgate.monero.AddressKind.INTEGRATED) return RegisterResult.Invalid("address")
        if (reportKind != 0 && reportKind != 1) return RegisterResult.Invalid("reportKind")
        if (expiresAt <= now) return RegisterResult.Invalid("expiresAt")
        val confirmations = minConfirmations ?: defaultConfirmations
        if (confirmations !in 1..100) return RegisterResult.Invalid("minConfirmations")
        val terms = runCatching { RosenDealTerms.decode(encodedTerms, indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount) }.getOrElse {
            return RegisterResult.Invalid("encodedTerms")
        }
        val field = if (reportKind == 0) RosenMonero.AddressField.SERVICE_DEPOSIT else RosenMonero.AddressField.RECEIVING
        val amount = if (reportKind == 0) terms.sourceAmount else terms.minimumReceiveAmount
        val expected = RosenMonero.addressCommitment(info, field, terms.vaultId, terms.nonce, amount)
        val actual = if (reportKind == 0) terms.serviceDepositAddress else terms.receivingAddress
        if (!expected.contentEquals(actual)) return RegisterResult.Invalid("addressCommitment")
        val dealId = terms.dealId.toHex()
        if (indexer.deals.values.none { it.box.bytes(4).contentEquals(terms.dealId) }) return RegisterResult.Invalid("untracked_deal")
        val entry = RosenWatchEntry(dealId, encodedTerms, address, reportKind, amount.toULong(), expiresAt, confirmations)
        return try {
            store.register(entry)
            log.info("Rosen watch registered dealId=$dealId minConfirmations=$confirmations")
            RegisterResult.Registered(dealId)
        } catch (_: RosenWatchConflict) {
            RegisterResult.Conflict
        }
    }

    suspend fun attest(dealId: String, txid: String, proof: String, reportHeight: Long, currentHeight: Long, now: Long, reportKind: Int? = null): AttestOutcome =
        attest(dealId, listOf(MoneroPaymentProof(txid, proof)), reportHeight, currentHeight, now, reportKind)

    /** Verifies the complete payment set of a deal and, if it holds, binds it to the watch and signs its digest. */
    suspend fun attest(
        dealId: String,
        payments: List<MoneroPaymentProof>,
        reportHeight: Long,
        currentHeight: Long,
        now: Long,
        reportKind: Int? = null,
    ): AttestOutcome = lockOf(dealId).withLock { attestLocked(dealId, payments, reportHeight, currentHeight, now, reportKind) }

    private suspend fun attestLocked(
        dealId: String,
        payments: List<MoneroPaymentProof>,
        reportHeight: Long,
        currentHeight: Long,
        now: Long,
        reportKind: Int?,
    ): AttestOutcome {
        val entry = (if (reportKind == null) store.find(dealId) else store.find(dealId, reportKind)) ?: return AttestOutcome.Rejected("unknown_deal")
        refusal(entry, now)?.let { return AttestOutcome.Rejected(it) }
        val ready = when (val evaluation = evaluate(entry, payments)) {
            is SetEvaluation.Rejected -> return AttestOutcome.Rejected(evaluation.reason)
            is SetEvaluation.Pending -> return AttestOutcome.Pending(evaluation.confirmations, evaluation.required)
            is SetEvaluation.Short -> return AttestOutcome.Short(evaluation.received, evaluation.required)
            is SetEvaluation.Ready -> evaluation
        }
        if (entry.bound) boundRefusal(entry, ready)?.let { return AttestOutcome.Rejected(it) }
        // Bind before signing: from here on this watch can only ever sign this digest. The store
        // decides on the watch as it is stored now; a watch that holds this digest already is left as it is.
        val bound = bindingOf(entry, ready, RosenWatchStatus.CONFIRMING)
        bindRefusal(store.bind(bound))?.let { return AttestOutcome.Rejected(it) }
        val request = PaymentRequest(
            hexToBytes(dealId), entry.reportKind, ready.eventDigest, reportHeight, currentHeight, now,
            ready.payments.first().txid, entry.expiresAt, ready.payments.drop(1).map { it.txid },
        )
        return when (val result = signer.attest(request)) {
            is OperatorResult.Accepted -> {
                // The stamp leaves this method only once the signed state is stored.
                bindRefusal(store.bind(bound.copy(status = RosenWatchStatus.SIGNED)))?.let { return AttestOutcome.Rejected("binding_lost") }
                log.info("Rosen payment signed dealId=$dealId payments=${ready.payments.size}")
                AttestOutcome.Accepted(result.value)
            }
            is OperatorResult.Rejected -> {
                // The signer gave a clear no. A binding that is still CONFIRMING has no signature and
                // is released; the store leaves a SIGNED one alone. A signer that fails without an
                // answer leaves the binding in place.
                store.unbind(bound)
                AttestOutcome.Rejected(result.reason)
            }
        }
    }

    suspend fun collect(dealId: String, txid: String, proof: String, now: Long, reportKind: Int? = null): CollectOutcome =
        collect(dealId, listOf(MoneroPaymentProof(txid, proof)), now, reportKind)

    /** Verifies the complete payment set of a deal and records its digest, without asking a signer. */
    suspend fun collect(dealId: String, payments: List<MoneroPaymentProof>, now: Long, reportKind: Int? = null): CollectOutcome =
        lockOf(dealId).withLock { collectLocked(dealId, payments, now, reportKind) }

    private suspend fun collectLocked(dealId: String, payments: List<MoneroPaymentProof>, now: Long, reportKind: Int?): CollectOutcome {
        val entry = (if (reportKind == null) store.find(dealId) else store.find(dealId, reportKind)) ?: return CollectOutcome.Rejected("unknown_deal")
        refusal(entry, now)?.let { return CollectOutcome.Rejected(it) }
        val ready = when (val evaluation = evaluate(entry, payments)) {
            is SetEvaluation.Rejected -> return CollectOutcome.Rejected(evaluation.reason)
            is SetEvaluation.Pending -> return CollectOutcome.Pending(evaluation.confirmations, evaluation.required)
            is SetEvaluation.Short -> return CollectOutcome.Short(evaluation.received, evaluation.required)
            is SetEvaluation.Ready -> evaluation
        }
        if (entry.bound) boundRefusal(entry, ready)?.let { return CollectOutcome.Rejected(it) }
        bindRefusal(store.bind(bindingOf(entry, ready, RosenWatchStatus.SIGNED)))?.let { return CollectOutcome.Rejected(it) }
        val first = ready.payments.first()
        return CollectOutcome.Accepted(ready.eventDigest.toHex(), first.inclusionHeight, first.inclusionBlockHash)
    }

    /**
     * Why this watch takes no request at all, or null. After its expiry a watch
     * gets no new stamp. A watch that is already SIGNED is left as it is then:
     * its stamp may be in a report that is still open to dispute, and the time
     * in a request is the sender's.
     */
    private fun refusal(entry: RosenWatchEntry, now: Long): String? {
        if (entry.status == RosenWatchStatus.EXPIRED) return "expired"
        if (now >= entry.expiresAt) {
            if (entry.status != RosenWatchStatus.SIGNED) store.transition(entry, RosenWatchStatus.EXPIRED)
            return "expired"
        }
        if (entry.status == RosenWatchStatus.REORGED) return "reorged"
        if (entry.status == RosenWatchStatus.REJECTED) return entry.rejectReason ?: "bad_proof"
        return null
    }

    /** The txids a bound watch is tied to, lowercase. */
    private fun boundTxids(entry: RosenWatchEntry): Set<String> = entry.boundPayments().map { it.txid.lowercase() }.toSet()

    /**
     * A bound watch signs its own set again (for a new report height) and nothing
     * else. The same transactions in another block, at another height or at the
     * same one, mean a reorg moved one of them; that is final for the watch, as
     * a reorg is today.
     */
    private fun boundRefusal(entry: RosenWatchEntry, ready: SetEvaluation.Ready): String? {
        val stored = entry.boundPayments().associateBy { it.txid.lowercase() }
        if (stored.keys != ready.payments.map { it.txid }.toSet()) return "already_signed"
        val sameBlocks = ready.payments.all { payment ->
            val known = stored.getValue(payment.txid)
            known.inclusionHeight == payment.inclusionHeight && known.inclusionBlockHash.equals(payment.inclusionBlockHash, ignoreCase = true)
        }
        if (sameBlocks) return if (entry.eventDigest == ready.eventDigest.toHex()) null else "already_signed"
        if (store.transition(entry, RosenWatchStatus.REORGED)) log.warn("Rosen payment reorged dealId=${entry.dealId}")
        return "reorged"
    }

    private fun bindRefusal(result: RosenBindResult): String? = when (result) {
        RosenBindResult.Bound -> null
        RosenBindResult.AlreadyBound -> "already_signed"
        RosenBindResult.TxidTaken -> "replay"
        RosenBindResult.OutputKeyTaken -> "output_key_reused"
        RosenBindResult.Unsupported -> "multi_payment_unsupported"
    }

    private fun bindingOf(entry: RosenWatchEntry, ready: SetEvaluation.Ready, status: RosenWatchStatus): RosenWatchEntry {
        val first = ready.payments.first()
        return entry.copy(
            status = status,
            txid = first.txid,
            proof = first.proof,
            inclusionHeight = first.inclusionHeight,
            inclusionBlockHash = first.inclusionBlockHash,
            eventDigest = ready.eventDigest.toHex(),
            payments = ready.payments,
        )
    }

    /**
     * Checks a complete payment set and writes nothing. In order: count and txid
     * form; on a bound watch, exactly the bound txids; no txid of another deal;
     * every tx proof good, mined and paying something; every transaction found,
     * once; none in the pool; `unlock_time` 0; in every transaction, the
     * outputs its proof pays to the deal address found, and their one-time
     * keys distinct across the set; every transaction listed in the block at
     * its height, whose hash is taken from that same answer; enough
     * confirmations on every payment; the sum reaches the deal amount.
     */
    private suspend fun evaluate(entry: RosenWatchEntry, requested: List<MoneroPaymentProof>): SetEvaluation {
        if (requested.isEmpty() || requested.size > Event.MAX_SET_PAYMENTS) return SetEvaluation.Rejected("bad_payment_count")
        val proofs = requested.map { payment ->
            if (payment.txid.length != 64) return SetEvaluation.Rejected("bad_txid")
            val bytes = runCatching { hexToBytes(payment.txid) }.getOrElse { return SetEvaluation.Rejected("bad_txid") }
            bytes to payment.proof
        }.sortedWith { a, b -> Event.TXID_ORDER.compare(a.first, b.first) }
        for (i in 1 until proofs.size) {
            if (proofs[i - 1].first.contentEquals(proofs[i].first)) return SetEvaluation.Rejected("duplicate_txid")
        }
        val txids = proofs.map { it.first.toHex() }
        // A bound watch answers for its own set only, whatever else is true of the request.
        if (entry.bound && boundTxids(entry) != txids.toSet()) return SetEvaluation.Rejected("already_signed")
        for (txid in txids) {
            val attachedDeal = store.dealForTxid(txid)
            if (attachedDeal != null && attachedDeal != entry.dealId) return SetEvaluation.Rejected("replay")
        }

        val message = ProofMessage.proofMessage(hexToBytes(entry.dealId))
        var received = 0uL
        for ((index, txid) in txids.withIndex()) {
            val proofResult = wallet.checkTxProof(txid, entry.address, message, proofs[index].second)
            if (!proofResult.good || proofResult.inPool) return SetEvaluation.Rejected("bad_proof")
            if (proofResult.received == 0uL) return SetEvaluation.Rejected("no_payment")
            val sum = received + proofResult.received
            if (sum < received) return SetEvaluation.Rejected("amount_overflow")
            received = sum
        }

        val records = daemon.getTransactions(txids)
        val found = records.associateBy { it.txHash.lowercase() }
        // Two records for one transaction: the daemon's answer cannot be read as evidence.
        if (found.size != records.size) return SetEvaluation.Rejected("tx_details_unavailable")
        val transactions = txids.map { found[it] ?: return SetEvaluation.Rejected("tx_not_found") }
        val currentMoneroHeight = daemon.getInfo().height
        if (transactions.any { it.blockHeight == null || it.inPool }) return SetEvaluation.Pending(0, entry.minConfirmations)
        // A good tx proof says the outputs exist, not that they can be spent: a locked
        // output cannot be spent yet, and of two outputs with one key only one ever can.
        if (transactions.any { it.unlockTime != 0uL }) return SetEvaluation.Rejected("locked_output")
        if (transactions.any { it.outputKeys.isEmpty() }) return SetEvaluation.Rejected("tx_details_unavailable")
        // Only the outputs that pay the deal address matter here; the others (change, other
        // receivers) belong to someone else and say nothing about this deal.
        val address = MoneroAddress.decodeAddress(entry.address)
        val paid = transactions.mapIndexed { index, tx ->
            paidOutputs.find(tx, address, message, proofs[index].second) ?: return SetEvaluation.Rejected("bad_proof")
        }
        val paidKeys = paid.flatMap { it.keys }
        if (paid.any { it.keys.isEmpty() }) return SetEvaluation.Rejected("bad_proof")
        if (paidKeys.toSet().size != paidKeys.size) return SetEvaluation.Rejected("duplicate_output_key")
        // The same one-time key can pay two addresses without harm, so a key is named with its address.
        val addressKeys = address.bytes.copyOfRange(1, 65).toHex()

        // The block hash is recorded only from an answer that also lists the transaction: if the
        // chain changed since get_transactions, the block now at that height may not hold it.
        val blocks = mutableMapOf<Long, DaemonBlock>()
        val payments = txids.mapIndexed { index, txid ->
            val inclusionHeight = transactions[index].blockHeight ?: return SetEvaluation.Pending(0, entry.minConfirmations)
            val block = blocks.getOrPut(inclusionHeight) { daemon.getBlockByHeight(inclusionHeight) }
            if (block.txHashes.none { it.equals(txid, ignoreCase = true) }) return SetEvaluation.Pending(0, entry.minConfirmations)
            RosenWatchPayment(
                txid = txid,
                proof = proofs[index].second,
                inclusionHeight = inclusionHeight,
                inclusionBlockHash = block.hash,
                outputKeys = paid[index].keys.map { "$addressKeys:$it" },
                reservesOutputs = paid[index].byPayer,
            )
        }
        val confirmations = payments.minOf { currentMoneroHeight - it.inclusionHeight }
        if (confirmations < entry.minConfirmations) return SetEvaluation.Pending(confirmations.coerceAtLeast(0), entry.minConfirmations)
        if (received < entry.amountPiconero) return SetEvaluation.Short(received, entry.amountPiconero)

        val deal = hexToBytes(entry.dealId)
        val eventDigest = if (payments.size == 1) {
            Event.eventId(
                Event.eventBytes(
                    address = address,
                    version = 1,
                    eventType = 1,
                    invoiceId = deal,
                    txid = hexToBytes(payments[0].txid),
                    amountPiconero = entry.amountPiconero,
                    blockHeight = payments[0].inclusionHeight.toULong(),
                ),
            )
        } else {
            Event.eventSetId(
                Event.eventSetBytes(
                    address = address,
                    invoiceId = deal,
                    amountPiconero = entry.amountPiconero,
                    payments = payments.map { Event.SetPayment(hexToBytes(it.txid), it.inclusionHeight.toULong()) },
                ),
            )
        }
        return SetEvaluation.Ready(payments, eventDigest)
    }

    suspend fun isCurrent(stamp: PaymentStamp): Boolean {
        val entry = store.find(stamp.dealId, stamp.reportKind) ?: return false
        if (entry.status != RosenWatchStatus.SIGNED || entry.reportKind != stamp.reportKind || entry.eventDigest != stamp.eventDigest) return false
        val payments = entry.boundPayments()
        if (payments.isEmpty()) return false
        val height = daemon.getInfo().height
        // Every payment of the set must still sit in the block it was signed for.
        return payments.all { payment ->
            val canonicalHash = runCatching { daemon.getBlockHeaderByHeight(payment.inclusionHeight).hash }.getOrNull()
            canonicalHash.equals(payment.inclusionBlockHash, ignoreCase = true) && height - payment.inclusionHeight >= entry.minConfirmations
        }
    }

    suspend fun checkReorgs() {
        val info = daemon.getInfo()
        val height = info.height
        // A daemon that is still catching up has a short chain without any reorg.
        val caughtUp = info.targetHeight <= height
        store.byStatus(RosenWatchStatus.CONFIRMING, RosenWatchStatus.SIGNED).forEach { entry ->
            val payments = entry.boundPayments()
            if (payments.isEmpty()) return@forEach
            // A reorg of any payment ends the whole watch. `height` is the chain length, so the newest
            // block is at height - 1: a chain no longer than a payment's height has lost its block,
            // unless the daemon is only behind; then nothing is decided for that payment this round.
            // A header the daemon cannot serve right now is not a reorg, and it does not hide the
            // other payments: they are still looked at, this one again on the next round.
            val reorged = payments.any { payment ->
                if (height <= payment.inclusionHeight) return@any caughtUp
                val canonicalHash = runCatching { daemon.getBlockHeaderByHeight(payment.inclusionHeight).hash }.getOrNull() ?: return@any false
                !canonicalHash.equals(payment.inclusionBlockHash, ignoreCase = true)
            }
            if (reorged && store.transition(entry, RosenWatchStatus.REORGED)) {
                log.warn("Rosen payment reorged dealId=${entry.dealId}")
            }
        }
    }
}
