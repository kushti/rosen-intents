package p2pgate.monero.verifier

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

class RosenMoneroPipeline(
    private val indexer: RosenIndexer,
    private val store: RosenWatchStore,
    private val daemon: MoneroDaemonRpc,
    private val wallet: MoneroWalletRpc,
    private val signer: RosenPaymentSigner,
    private val network: Network,
    private val defaultConfirmations: Int = 10,
    private val log: EventLog,
) {
    sealed interface RegisterResult {
        data class Registered(val dealId: String) : RegisterResult
        data class Invalid(val field: String) : RegisterResult
        data object Conflict : RegisterResult
    }

    sealed interface AttestOutcome {
        data class Accepted(val stamp: PaymentStamp) : AttestOutcome
        data class Pending(val confirmations: Long, val required: Int) : AttestOutcome
        data class Rejected(val reason: String) : AttestOutcome
    }

    sealed interface CollectOutcome {
        data class Accepted(val eventDigest: String, val inclusionHeight: Long, val inclusionBlockHash: String) : CollectOutcome
        data class Pending(val confirmations: Long, val required: Int) : CollectOutcome
        data class Rejected(val reason: String) : CollectOutcome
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

    suspend fun attest(dealId: String, txid: String, proof: String, reportHeight: Long, currentHeight: Long, now: Long, reportKind: Int? = null): AttestOutcome {
        val entry = (if (reportKind == null) store.find(dealId) else store.find(dealId, reportKind)) ?: return AttestOutcome.Rejected("unknown_deal")
        if (entry.status == RosenWatchStatus.EXPIRED || now >= entry.expiresAt) {
            store.update(entry.copy(status = RosenWatchStatus.EXPIRED))
            return AttestOutcome.Rejected("expired")
        }
        if (entry.status == RosenWatchStatus.REORGED) return AttestOutcome.Rejected("reorged")
        if (entry.status == RosenWatchStatus.REJECTED) return AttestOutcome.Rejected(entry.rejectReason ?: "bad_proof")
        if (txid.length != 64 || runCatching { hexToBytes(txid) }.isFailure) return AttestOutcome.Rejected("bad_txid")
        val attachedDeal = store.dealForTxid(txid)
        if (attachedDeal != null && attachedDeal != dealId) return AttestOutcome.Rejected("replay")

        val message = ProofMessage.proofMessage(hexToBytes(dealId))
        val proofResult = wallet.checkTxProof(txid, entry.address, message, proof)
        if (!proofResult.good || proofResult.inPool) return AttestOutcome.Rejected("bad_proof")
        if (proofResult.received < entry.amountPiconero) {
            store.update(entry.copy(status = RosenWatchStatus.REJECTED, rejectReason = "wrong_amount"))
            return AttestOutcome.Rejected("wrong_amount")
        }
        val daemonTx = daemon.getTransactions(listOf(txid)).firstOrNull() ?: return AttestOutcome.Rejected("tx_not_found")
        if (!daemonTx.txHash.equals(txid, ignoreCase = true)) return AttestOutcome.Rejected("height_mismatch")
        val inclusionHeight = daemonTx.blockHeight
        val currentMoneroHeight = daemon.getInfo().height
        if (inclusionHeight == null || daemonTx.inPool) {
            store.update(entry.copy(status = RosenWatchStatus.CONFIRMING, txid = txid, proof = proof))
            return AttestOutcome.Pending(0, entry.minConfirmations)
        }
        val blockHash = daemon.getBlockHeaderByHeight(inclusionHeight).hash
        val confirmations = currentMoneroHeight - inclusionHeight
        val pending = entry.copy(
            status = RosenWatchStatus.CONFIRMING,
            txid = txid,
            proof = proof,
            inclusionHeight = inclusionHeight,
            inclusionBlockHash = blockHash,
        )
        if (confirmations < entry.minConfirmations) {
            store.update(pending)
            return AttestOutcome.Pending(confirmations, entry.minConfirmations)
        }

        val address = MoneroAddress.decodeAddress(entry.address)
        val eventBytes = Event.eventBytes(
            address = address,
            version = 1,
            eventType = 1,
            invoiceId = hexToBytes(dealId),
            txid = hexToBytes(txid),
            amountPiconero = entry.amountPiconero,
            blockHeight = inclusionHeight.toULong(),
        )
        val eventDigest = Event.eventId(eventBytes)
        val request = PaymentRequest(hexToBytes(dealId), entry.reportKind, eventDigest, reportHeight, currentHeight, now, txid, entry.expiresAt)
        return when (val result = signer.attest(request)) {
            is OperatorResult.Accepted -> {
                store.update(pending.copy(status = RosenWatchStatus.SIGNED, eventDigest = eventDigest.toHex()))
                log.info("Rosen payment signed dealId=$dealId")
                AttestOutcome.Accepted(result.value)
            }
            is OperatorResult.Rejected -> {
                store.update(pending)
                AttestOutcome.Rejected(result.reason)
            }
        }
    }

    suspend fun collect(dealId: String, txid: String, proof: String, now: Long, reportKind: Int? = null): CollectOutcome {
        val entry = (if (reportKind == null) store.find(dealId) else store.find(dealId, reportKind)) ?: return CollectOutcome.Rejected("unknown_deal")
        if (entry.status == RosenWatchStatus.EXPIRED || now >= entry.expiresAt) {
            store.update(entry.copy(status = RosenWatchStatus.EXPIRED))
            return CollectOutcome.Rejected("expired")
        }
        if (entry.status == RosenWatchStatus.REORGED) return CollectOutcome.Rejected("reorged")
        if (entry.status == RosenWatchStatus.REJECTED) return CollectOutcome.Rejected(entry.rejectReason ?: "bad_proof")
        if (txid.length != 64 || runCatching { hexToBytes(txid) }.isFailure) return CollectOutcome.Rejected("bad_txid")
        val attachedDeal = store.dealForTxid(txid)
        if (attachedDeal != null && attachedDeal != dealId) return CollectOutcome.Rejected("replay")
        val message = ProofMessage.proofMessage(hexToBytes(dealId))
        val proofResult = wallet.checkTxProof(txid, entry.address, message, proof)
        if (!proofResult.good || proofResult.inPool) return CollectOutcome.Rejected("bad_proof")
        if (proofResult.received < entry.amountPiconero) {
            store.update(entry.copy(status = RosenWatchStatus.REJECTED, rejectReason = "wrong_amount"))
            return CollectOutcome.Rejected("wrong_amount")
        }
        val daemonTx = daemon.getTransactions(listOf(txid)).firstOrNull() ?: return CollectOutcome.Rejected("tx_not_found")
        if (!daemonTx.txHash.equals(txid, ignoreCase = true)) return CollectOutcome.Rejected("height_mismatch")
        val inclusionHeight = daemonTx.blockHeight
        val currentMoneroHeight = daemon.getInfo().height
        if (inclusionHeight == null || daemonTx.inPool) {
            store.update(entry.copy(status = RosenWatchStatus.CONFIRMING, txid = txid, proof = proof))
            return CollectOutcome.Pending(0, entry.minConfirmations)
        }
        val blockHash = daemon.getBlockHeaderByHeight(inclusionHeight).hash
        val confirmations = currentMoneroHeight - inclusionHeight
        val pending = entry.copy(
            status = RosenWatchStatus.CONFIRMING,
            txid = txid,
            proof = proof,
            inclusionHeight = inclusionHeight,
            inclusionBlockHash = blockHash,
        )
        if (confirmations < entry.minConfirmations) {
            store.update(pending)
            return CollectOutcome.Pending(confirmations, entry.minConfirmations)
        }
        val address = MoneroAddress.decodeAddress(entry.address)
        val eventBytes = Event.eventBytes(
            address = address,
            version = 1,
            eventType = 1,
            invoiceId = hexToBytes(dealId),
            txid = hexToBytes(txid),
            amountPiconero = entry.amountPiconero,
            blockHeight = inclusionHeight.toULong(),
        )
        val eventDigest = Event.eventId(eventBytes)
        store.update(pending.copy(status = RosenWatchStatus.SIGNED, eventDigest = eventDigest.toHex()))
        return CollectOutcome.Accepted(eventDigest.toHex(), inclusionHeight, blockHash)
    }

    suspend fun isCurrent(stamp: PaymentStamp): Boolean {
        val entry = store.find(stamp.dealId, stamp.reportKind) ?: return false
        if (entry.status != RosenWatchStatus.SIGNED || entry.reportKind != stamp.reportKind || entry.eventDigest != stamp.eventDigest) return false
        val inclusionHeight = entry.inclusionHeight ?: return false
        val inclusionHash = entry.inclusionBlockHash ?: return false
        val canonicalHash = runCatching { daemon.getBlockHeaderByHeight(inclusionHeight).hash }.getOrNull() ?: return false
        if (canonicalHash != inclusionHash) return false
        return daemon.getInfo().height - inclusionHeight >= entry.minConfirmations
    }

    suspend fun checkReorgs() {
        val height = daemon.getInfo().height
        store.byStatus(RosenWatchStatus.CONFIRMING, RosenWatchStatus.SIGNED).forEach { entry ->
            val inclusion = entry.inclusionHeight ?: return@forEach
            val reorged = height < inclusion || runCatching { daemon.getBlockHeaderByHeight(inclusion).hash }.getOrNull() != entry.inclusionBlockHash
            if (reorged) {
                store.update(entry.copy(status = RosenWatchStatus.REORGED))
                log.warn("Rosen payment reorged dealId=${entry.dealId}")
            }
        }
    }
}
