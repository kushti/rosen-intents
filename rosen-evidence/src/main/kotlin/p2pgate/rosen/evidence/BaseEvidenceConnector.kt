package p2pgate.rosen.evidence

import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp

data class ChainBlockRef(val height: Long, val hash: String)

sealed interface Evaluation {
    data class Pending(val inclusionHeight: Long?, val inclusionBlockHash: String?, val confirmations: Long, val required: Int) : Evaluation
    data class Accepted(val inclusionHeight: Long, val inclusionBlockHash: String, val eventDigest: ByteArray) : Evaluation
    data class Rejected(val reason: String, val terminal: Boolean = false) : Evaluation
}

abstract class BaseEvidenceConnector(
    override val chainKey: String,
    override val wireChainId: Int,
    protected val network: String,
    private val indexer: RosenIndexer,
    private val watches: EvidenceWatchStore,
    private val signer: RosenPaymentSigner,
    private val defaultConfirmations: Int,
) : EvidenceConnector {
    override suspend fun register(request: WatchRequest): RegisterResult {
        if (request.reportKind !in 0..1) return RegisterResult.Invalid("reportKind")
        if (request.expiresAt <= request.now) return RegisterResult.Invalid("expiresAt")
        val confirmations = request.minConfirmations ?: defaultConfirmations
        if (confirmations !in 1..100_000) return RegisterResult.Invalid("minConfirmations")
        val terms = runCatching { RosenDealTerms.decode(request.encodedTerms, indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount) }.getOrElse {
            return RegisterResult.Invalid("encodedTerms")
        }
        if (indexer.deals.values.none { it.box.bytes(4).contentEquals(terms.dealId) }) return RegisterResult.Invalid("untracked_deal")
        val amount = if (request.reportKind == 0) terms.sourceAmount else terms.minimumReceiveAmount
        val expectedAsset = if (request.reportKind == 0) terms.sourceAsset else terms.destinationAsset
        if (!supportsAsset(expectedAsset)) return RegisterResult.Invalid("asset")
        val field = if (request.reportKind == 0) 1 else 2
        val commitment = try {
            prepareRecipient(request.address, field, terms.vaultId, terms.nonce, amount)
        } catch (_: Throwable) {
            return RegisterResult.Invalid("address")
        }
        val actual = if (request.reportKind == 0) terms.serviceDepositAddress else terms.receivingAddress
        if (!commitment.contentEquals(actual)) return RegisterResult.Invalid("addressCommitment")
        val entry = EvidenceWatch(
            chainKey, terms.dealId.toHex(), request.encodedTerms, request.address, commitment, expectedAsset,
            request.reportKind, amount.toULong(), request.expiresAt, confirmations,
        )
        return try {
            RegisterResult.Registered(watches.register(entry).dealId)
        } catch (_: EvidenceWatchConflict) {
            RegisterResult.Conflict
        }
    }

    override suspend fun attest(request: EvidenceRequest): AttestOutcome {
        if (request.payments.isNotEmpty()) return AttestOutcome.Rejected("multi_payment_unsupported")
        val watch = watches.find(chainKey, request.dealId, request.reportKind) ?: return AttestOutcome.Rejected("unknown_deal")
        if (watch.status == EvidenceWatchStatus.EXPIRED || request.now >= watch.expiresAt) {
            watches.update(watch.copy(status = EvidenceWatchStatus.EXPIRED))
            return AttestOutcome.Rejected("expired")
        }
        if (watch.status == EvidenceWatchStatus.REORGED) return AttestOutcome.Rejected("reorged")
        if (watch.status == EvidenceWatchStatus.SIGNED) return AttestOutcome.Rejected("already_signed")
        if (watch.status == EvidenceWatchStatus.REJECTED) return AttestOutcome.Rejected(watch.rejectReason ?: "bad_evidence")
        if (watch.locator != null && watch.locator != request.locator) return AttestOutcome.Rejected("locator_conflict")
        if (request.locator.transactionId.length != 64 || request.locator.eventIndex < 0 ||
            runCatching { request.locator.transactionId.hexToBytes() }.isFailure
        ) return AttestOutcome.Rejected("bad_locator")
        val attached = watches.dealForLocator(chainKey, request.locator)
        if (attached != null && attached != request.dealId) return AttestOutcome.Rejected("replay")
        return when (val result = evaluate(request, watch)) {
            is Evaluation.Pending -> {
                watches.update(watch.copy(
                    status = EvidenceWatchStatus.CONFIRMING, locator = request.locator, proof = request.proof,
                    inclusionHeight = result.inclusionHeight, inclusionBlockHash = result.inclusionBlockHash,
                ))
                AttestOutcome.Pending(result.confirmations, result.required)
            }
            is Evaluation.Rejected -> {
                if (result.terminal) watches.update(watch.copy(status = EvidenceWatchStatus.REJECTED, rejectReason = result.reason))
                AttestOutcome.Rejected(result.reason)
            }
            is Evaluation.Accepted -> {
                val payment = PaymentRequest(
                    request.dealId.hexToBytes(), request.reportKind, result.eventDigest, request.reportHeight,
                    request.currentHeight, request.now, request.locator.transactionId, watch.expiresAt,
                )
                when (val signed = signer.attest(payment)) {
                    is OperatorResult.Accepted -> {
                        watches.update(watch.copy(
                            status = EvidenceWatchStatus.SIGNED, locator = request.locator, proof = request.proof,
                            inclusionHeight = result.inclusionHeight, inclusionBlockHash = result.inclusionBlockHash,
                            eventDigest = result.eventDigest.toHex(),
                        ))
                        AttestOutcome.Accepted(signed.value)
                    }
                    is OperatorResult.Rejected -> AttestOutcome.Rejected(signed.reason)
                }
            }
        }
    }

    override suspend fun collect(request: EvidenceRequest): Evaluation {
        if (request.payments.isNotEmpty()) return Evaluation.Rejected("multi_payment_unsupported")
        val watch = watches.find(chainKey, request.dealId, request.reportKind) ?: return Evaluation.Rejected("unknown_deal")
        if (watch.status == EvidenceWatchStatus.EXPIRED || request.now >= watch.expiresAt) {
            watches.update(watch.copy(status = EvidenceWatchStatus.EXPIRED))
            return Evaluation.Rejected("expired")
        }
        if (watch.status == EvidenceWatchStatus.REORGED) return Evaluation.Rejected("reorged")
        if (watch.status == EvidenceWatchStatus.REJECTED) return Evaluation.Rejected(watch.rejectReason ?: "bad_evidence")
        if (watch.locator != null && watch.locator != request.locator) return Evaluation.Rejected("locator_conflict")
        if (request.locator.transactionId.length != 64 || request.locator.eventIndex < 0 ||
            runCatching { request.locator.transactionId.hexToBytes() }.isFailure
        ) return Evaluation.Rejected("bad_locator")
        val attached = watches.dealForLocator(chainKey, request.locator)
        if (attached != null && attached != request.dealId) return Evaluation.Rejected("replay")
        return when (val result = evaluate(request, watch)) {
            is Evaluation.Pending -> {
                watches.update(watch.copy(
                    status = EvidenceWatchStatus.CONFIRMING, locator = request.locator, proof = request.proof,
                    inclusionHeight = result.inclusionHeight, inclusionBlockHash = result.inclusionBlockHash,
                ))
                result
            }
            is Evaluation.Rejected -> {
                if (result.terminal) watches.update(watch.copy(status = EvidenceWatchStatus.REJECTED, rejectReason = result.reason))
                result
            }
            is Evaluation.Accepted -> {
                watches.update(watch.copy(
                    status = EvidenceWatchStatus.SIGNED, locator = request.locator, proof = request.proof,
                    inclusionHeight = result.inclusionHeight, inclusionBlockHash = result.inclusionBlockHash,
                    eventDigest = result.eventDigest.toHex(),
                ))
                result
            }
        }
    }

    override suspend fun isCurrent(stamp: PaymentStamp): Boolean {
        val watch = watches.findByDigest(stamp.dealId, stamp.reportKind, stamp.eventDigest) ?: return false
        if (watch.status != EvidenceWatchStatus.SIGNED) return false
        val height = watch.inclusionHeight ?: return false
        val expectedHash = watch.inclusionBlockHash ?: return false
        val current = runCatching { currentBlock(height) }.getOrNull() ?: return false
        return current.hash == expectedHash && currentEnough(watch)
    }

    protected open suspend fun currentEnough(watch: EvidenceWatch): Boolean {
        val height = watch.inclusionHeight ?: return false
        return headHeight() - height >= watch.minConfirmations
    }

    override suspend fun checkReorgs() {
        val head = headHeight()
        watches.byStatus(chainKey, EvidenceWatchStatus.CONFIRMING, EvidenceWatchStatus.SIGNED).forEach { watch ->
            val height = watch.inclusionHeight ?: return@forEach
            val current = runCatching { currentBlock(height) }.getOrNull()
            if (head < height || current?.hash != watch.inclusionBlockHash) {
                watches.update(watch.copy(status = EvidenceWatchStatus.REORGED))
            }
        }
    }

    override suspend fun health(): ConnectorHealth = ConnectorHealth(mapOf(chainKey to runCatching { headHeight() }.isSuccess))

    protected open fun supportsAsset(assetId: ByteArray): Boolean = assetId.contentEquals(assetIdBytes())

    protected abstract fun assetIdBytes(): ByteArray
    protected abstract suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray
    protected abstract suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation
    protected abstract suspend fun currentBlock(height: Long): ChainBlockRef?
    protected abstract suspend fun headHeight(): Long
}
