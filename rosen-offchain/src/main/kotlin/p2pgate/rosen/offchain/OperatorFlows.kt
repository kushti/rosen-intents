package p2pgate.rosen.offchain

import java.math.BigInteger
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PreDealStamp

data class PreDealRequest(
    val encodedTerms: ByteArray,
    val serviceSignature: ByteArray,
    val expiresAt: Long,
)

data class PaymentRequest(
    val dealId: ByteArray,
    val reportKind: Int,
    val eventDigest: ByteArray,
    val reportHeight: Long,
    val currentHeight: Long,
    val now: Long,
    val txid: String,
    val expiresAt: Long,
    /** The other txids when the event digest covers several payments; all are reserved together with [txid]. */
    val additionalTxids: List<String> = emptyList(),
)

sealed interface OperatorResult<out T> {
    data class Accepted<T>(val value: T) : OperatorResult<T>
    data class Rejected(val reason: String) : OperatorResult<Nothing>
}

/** Validates pre-deal requests, reserves nonces, and signs attestation stamps for one operator. */
class AttestationOperator(
    private val indexer: RosenIndexer,
    private val safetyStore: SafetyStore,
    private val poolId: ByteArray,
    private val operatorIndex: Int,
    private val secret: BigInteger,
    private val traceSink: TraceSink = NoOpTraceSink,
) {
    init {
        val pool = indexer.pools[poolId.toHex()] ?: error("unknown attestation pool")
        require(pool.formed && pool.box.byteLists(4)[operatorIndex].contentEquals(RosenSchnorr.publicKey(secret)))
    }

    fun attest(request: PreDealRequest, now: Long): OperatorResult<PreDealStamp> {
        val result = attestInternal(request, now)
        traceOperator(traceSink, indexer.manifest.deploymentId, request.encodedTerms, "PreDealStampRequest", "${poolId.toHex()}:$operatorIndex", now, (result as? OperatorResult.Rejected)?.reason)
        return result
    }

    private fun attestInternal(request: PreDealRequest, now: Long): OperatorResult<PreDealStamp> {
        val terms = runCatching { RosenDealTerms.decode(request.encodedTerms, indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount) }.getOrElse {
            return OperatorResult.Rejected("invalid_terms")
        }
        val vault = indexer.vaults[terms.vaultId.toHex()] ?: return OperatorResult.Rejected("untracked_vault")
        if (vault.box.longs(8)[1] != 0L || terms.nonce != vault.box.long(6) + 1) return OperatorResult.Rejected("invalid_nonce")
        if (!RosenSchnorr.verify(vault.box.group(4), RosenProtocol.serviceMessage(request.encodedTerms), request.serviceSignature)) {
            return OperatorResult.Rejected("invalid_service_signature")
        }
        if (vault.box.bytes(9).toHex() != poolId.toHex()) return OperatorResult.Rejected("wrong_attestation_pool")
        val source = indexer.pools[terms.sourcePoolId.toHex()]
        val destination = indexer.pools[terms.destinationPoolId.toHex()]
        if (source?.formed != true || destination?.formed != true) return OperatorResult.Rejected("untracked_payment_pool")
        if (terms.payoutAmount >= vault.box.token(1).amount || vault.box.token(2).amount <= 1) return OperatorResult.Rejected("insufficient_vault_capacity")
        when (safetyStore.reserveNonce(terms.vaultId, terms.nonce, terms.dealId, request.expiresAt, now)) {
            ReservationResult.EXPIRED -> return OperatorResult.Rejected("expired")
            ReservationResult.CONFLICT -> return OperatorResult.Rejected("nonce_conflict")
            else -> Unit
        }
        val signature = RosenSchnorr.sign(secret, RosenProtocol.preDealMessage(poolId, terms.dealId))
        return OperatorResult.Accepted(
            PreDealStamp(
                indexer.manifest.deploymentId.toHex(), poolId.toHex(), terms.vaultId.toHex(), terms.nonce.toString(),
                terms.dealId.toHex(), operatorIndex, signature.toHex(), request.expiresAt.toString(),
            ),
        )
    }
}

/** Signing boundary used by evidence pipelines to request operator payment attestations. */
fun interface RosenPaymentSigner {
    fun attest(request: PaymentRequest): OperatorResult<PaymentStamp>
}

/** Validates payment requests, reserves txids, and signs payment stamps for one operator. */
class PaymentOperator(
    private val indexer: RosenIndexer,
    private val safetyStore: SafetyStore,
    private val poolId: ByteArray,
    private val operatorIndex: Int,
    private val secret: BigInteger,
    private val traceSink: TraceSink = NoOpTraceSink,
) : RosenPaymentSigner {
    init {
        val pool = indexer.pools[poolId.toHex()] ?: error("unknown payment pool")
        require(pool.formed && pool.box.byteLists(4)[operatorIndex].contentEquals(RosenSchnorr.publicKey(secret)))
    }

    override fun attest(request: PaymentRequest): OperatorResult<PaymentStamp> {
        val result = attestInternal(request)
        traceOperator(traceSink, indexer.manifest.deploymentId, request.dealId, "PaymentStampRequest", "${poolId.toHex()}:$operatorIndex", request.now, (result as? OperatorResult.Rejected)?.reason)
        return result
    }

    private fun attestInternal(request: PaymentRequest): OperatorResult<PaymentStamp> {
        val deal = indexer.deals.values.firstOrNull { it.box.bytes(4).contentEquals(request.dealId) }?.box
            ?: return OperatorResult.Rejected("untracked_deal")
        if (request.reportKind != 0 && request.reportKind != 1) return OperatorResult.Rejected("invalid_report_kind")
        val expectedPool = deal.byteLists(6)[if (request.reportKind == 0) 1 else 2]
        if (!expectedPool.contentEquals(poolId)) return OperatorResult.Rejected("wrong_payment_pool")
        if (request.reportKind == 0 && deal.longs(7)[3] != 0L) return OperatorResult.Rejected("invalid_deal_state")
        if (request.reportKind == 1 && deal.longs(7)[3] != 1L) return OperatorResult.Rejected("invalid_deal_state")
        if (!ReportHeightPolicy.acceptable(request.reportHeight, request.currentHeight, deal.longs(7)[2])) {
            return OperatorResult.Rejected("stale_report_height")
        }
        when (safetyStore.reserveTxids(listOf(request.txid) + request.additionalTxids, request.dealId, request.expiresAt, request.now)) {
            ReservationResult.EXPIRED -> return OperatorResult.Rejected("expired")
            ReservationResult.CONFLICT -> return OperatorResult.Rejected("txid_conflict")
            else -> Unit
        }
        val signature = RosenSchnorr.sign(
            secret,
            RosenProtocol.paymentMessage(poolId, request.dealId, request.reportKind, request.eventDigest, request.reportHeight),
        )
        return OperatorResult.Accepted(
            PaymentStamp(
                indexer.manifest.deploymentId.toHex(), poolId.toHex(), request.dealId.toHex(), request.reportKind,
                request.eventDigest.toHex(), request.reportHeight.toString(), operatorIndex, signature.toHex(),
            ),
        )
    }
}

private fun traceOperator(
    sink: TraceSink,
    deploymentId: ByteArray,
    objectBytes: ByteArray,
    type: String,
    actor: String,
    now: Long,
    error: String?,
) {
    val id = Blake2b256.digest(type.encodeToByteArray(), objectBytes, actor.encodeToByteArray()).toHex()
    val message = TraceMessage(
        messageId = id,
        traceId = Blake2b256.digest(if (type == "PreDealStampRequest") RosenProtocol.dealId(objectBytes) else objectBytes).toHex(),
        deploymentId = deploymentId.toHex(),
        requestId = id,
        messageType = type,
        sourceActor = actor,
        destinationActor = actor,
        transport = TraceTransport.WORKER,
        endpoint = actor,
        protocolObjectId = id,
        payloadHash = Blake2b256.digest(objectBytes).toHex(),
        payload = null,
        encrypted = true,
        sentAt = now,
    )
    sink.record(TraceRecord(message, traceObservation(message, if (error == null) TracePhase.COMPLETE else TracePhase.ERROR, actor, error ?: "signed", now, error)))
}
