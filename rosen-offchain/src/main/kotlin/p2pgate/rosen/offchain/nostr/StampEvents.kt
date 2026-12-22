package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

@Serializable
data class PreDealStamp(
    val deploymentId: String,
    val poolId: String,
    val vaultId: String,
    val nonce: String,
    val dealId: String,
    val operatorIndex: Int,
    val signature: String,
    val expiry: String,
)

@Serializable
data class PaymentStamp(
    val deploymentId: String,
    val poolId: String,
    val dealId: String,
    val reportKind: Int,
    val eventDigest: String,
    val reportHeight: String,
    val operatorIndex: Int,
    val signature: String,
)

@Serializable
data class DissolveStamp(
    val deploymentId: String,
    val poolId: String,
    val trackerBoxId: String,
    val operatorIndex: Int,
    val signature: String,
)

data class QuorumStamp(val indices: ByteArray, val signatures: List<ByteArray>)

object StampEvents {
    private val json = Json

    fun preDeal(secret: BigInteger, createdAt: Long, stamp: PreDealStamp, traceId: String? = null): NostrEvent =
        NostrEvent.sign(secret, createdAt, RosenEventKinds.PRE_DEAL_STAMP, eventTags(stamp.deploymentId, stamp.dealId, traceId), json.encodeToString(PreDealStamp.serializer(), stamp))

    fun payment(secret: BigInteger, createdAt: Long, stamp: PaymentStamp, traceId: String? = null): NostrEvent =
        NostrEvent.sign(secret, createdAt, RosenEventKinds.PAYMENT_STAMP, eventTags(stamp.deploymentId, stamp.dealId, traceId), json.encodeToString(PaymentStamp.serializer(), stamp))

    fun dissolve(secret: BigInteger, createdAt: Long, stamp: DissolveStamp, traceId: String? = null): NostrEvent =
        NostrEvent.sign(secret, createdAt, RosenEventKinds.DISSOLVE_STAMP, eventTags(stamp.deploymentId, stamp.trackerBoxId, traceId), json.encodeToString(DissolveStamp.serializer(), stamp))

    private fun eventTags(deploymentId: String, dealId: String, traceId: String?): List<List<String>> =
        listOfNotNull(listOf("d", dealId), listOf("deployment", deploymentId), traceId?.let { listOf("trace", it) })

    fun collectPreDeal(
        events: Collection<NostrEvent>,
        deploymentId: ByteArray,
        poolId: ByteArray,
        vaultId: ByteArray,
        nonce: Long,
        dealId: ByteArray,
        operatorKeys: List<ByteArray>,
        clockSeconds: Long,
    ): QuorumStamp? {
        val message = RosenProtocol.preDealMessage(poolId, dealId)
        val valid = events.asSequence().filter { it.kind == RosenEventKinds.PRE_DEAL_STAMP && it.verify() }
            .mapNotNull { runCatching { json.decodeFromString(PreDealStamp.serializer(), it.content) }.getOrNull() }
            .filter {
                it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() && it.vaultId == vaultId.toHex() &&
                    it.nonce == nonce.toString() && it.dealId == dealId.toHex() && it.expiry.toLongOrNull()?.let { expiry -> clockSeconds < expiry } == true
            }
            .filter { stamp ->
                runCatching {
                    val key = operatorKeys[stamp.operatorIndex]
                    RosenSchnorr.verify(key, message, stamp.signature.hexToBytes())
                }.getOrDefault(false)
            }
            .distinctBy { it.operatorIndex }.sortedBy { it.operatorIndex }.take(5).toList()
        if (valid.size < 5) return null
        return QuorumStamp(ByteArray(5) { valid[it].operatorIndex.toByte() }, valid.map { it.signature.hexToBytes() })
    }

    fun collectPayment(
        events: Collection<NostrEvent>,
        deploymentId: ByteArray,
        poolId: ByteArray,
        dealId: ByteArray,
        reportKind: Int,
        eventDigest: ByteArray,
        reportHeight: Long,
        operatorKeys: List<ByteArray>,
        evidenceCurrent: (PaymentStamp) -> Boolean = { true },
    ): QuorumStamp? {
        val message = RosenProtocol.paymentMessage(poolId, dealId, reportKind, eventDigest, reportHeight)
        val valid = events.asSequence().filter { it.kind == RosenEventKinds.PAYMENT_STAMP && it.verify() }
            .mapNotNull { runCatching { json.decodeFromString(PaymentStamp.serializer(), it.content) }.getOrNull() }
            .filter {
                it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() && it.dealId == dealId.toHex() &&
                    it.reportKind == reportKind && it.eventDigest == eventDigest.toHex() && it.reportHeight == reportHeight.toString()
            }
            .filter(evidenceCurrent)
            .filter { stamp ->
                runCatching {
                    RosenSchnorr.verify(operatorKeys[stamp.operatorIndex], message, stamp.signature.hexToBytes())
                }.getOrDefault(false)
            }
            .distinctBy { it.operatorIndex }.sortedBy { it.operatorIndex }.take(5).toList()
        if (valid.size < 5) return null
        return QuorumStamp(ByteArray(5) { valid[it].operatorIndex.toByte() }, valid.map { it.signature.hexToBytes() })
    }

    fun collectDissolve(
        events: Collection<NostrEvent>,
        deploymentId: ByteArray,
        poolId: ByteArray,
        trackerBoxId: ByteArray,
        operatorKeys: List<ByteArray>,
    ): QuorumStamp? {
        val message = RosenProtocol.dissolveMessage(poolId, trackerBoxId)
        val valid = events.asSequence().filter { it.kind == RosenEventKinds.DISSOLVE_STAMP && it.verify() }
            .mapNotNull { runCatching { json.decodeFromString(DissolveStamp.serializer(), it.content) }.getOrNull() }
            .filter {
                it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() &&
                    it.trackerBoxId == trackerBoxId.toHex()
            }
            .filter { stamp ->
                runCatching {
                    RosenSchnorr.verify(operatorKeys[stamp.operatorIndex], message, stamp.signature.hexToBytes())
                }.getOrDefault(false)
            }
            .distinctBy { it.operatorIndex }.sortedBy { it.operatorIndex }.take(5).toList()
        if (valid.size < 5) return null
        return QuorumStamp(ByteArray(5) { valid[it].operatorIndex.toByte() }, valid.map { it.signature.hexToBytes() })
    }
}
