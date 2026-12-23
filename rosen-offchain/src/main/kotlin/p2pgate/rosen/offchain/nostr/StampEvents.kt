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

/** Sorted operator indices and signatures forming a five-of-eight quorum. */
data class QuorumStamp(val indices: ByteArray, val signatures: List<ByteArray>)

/** Creates stamp events and collects sorted five-operator quorums from verified Nostr stamps. */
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
    ): QuorumStamp? = collect(
        events, RosenEventKinds.PRE_DEAL_STAMP, RosenProtocol.preDealMessage(poolId, dealId), operatorKeys,
        decode = { json.decodeFromString(PreDealStamp.serializer(), it) },
        matches = {
            it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() && it.vaultId == vaultId.toHex() &&
                it.nonce == nonce.toString() && it.dealId == dealId.toHex() && it.expiry.toLongOrNull()?.let { expiry -> clockSeconds < expiry } == true
        },
        operatorIndex = { it.operatorIndex },
        signature = { it.signature },
    )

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
    ): QuorumStamp? = collect(
        events, RosenEventKinds.PAYMENT_STAMP, RosenProtocol.paymentMessage(poolId, dealId, reportKind, eventDigest, reportHeight), operatorKeys,
        decode = { json.decodeFromString(PaymentStamp.serializer(), it) },
        matches = {
            it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() && it.dealId == dealId.toHex() &&
                it.reportKind == reportKind && it.eventDigest == eventDigest.toHex() && it.reportHeight == reportHeight.toString()
        },
        operatorIndex = { it.operatorIndex },
        signature = { it.signature },
        additionalCheck = evidenceCurrent,
    )

    fun collectDissolve(
        events: Collection<NostrEvent>,
        deploymentId: ByteArray,
        poolId: ByteArray,
        trackerBoxId: ByteArray,
        operatorKeys: List<ByteArray>,
    ): QuorumStamp? = collect(
        events, RosenEventKinds.DISSOLVE_STAMP, RosenProtocol.dissolveMessage(poolId, trackerBoxId), operatorKeys,
        decode = { json.decodeFromString(DissolveStamp.serializer(), it) },
        matches = {
            it.deploymentId == deploymentId.toHex() && it.poolId == poolId.toHex() && it.trackerBoxId == trackerBoxId.toHex()
        },
        operatorIndex = { it.operatorIndex },
        signature = { it.signature },
    )

    private fun <T> collect(
        events: Collection<NostrEvent>,
        kind: Int,
        message: ByteArray,
        operatorKeys: List<ByteArray>,
        decode: (String) -> T,
        matches: (T) -> Boolean,
        operatorIndex: (T) -> Int,
        signature: (T) -> String,
        additionalCheck: (T) -> Boolean = { true },
    ): QuorumStamp? {
        val valid = events.asSequence().filter { it.kind == kind && it.verify() }
            .mapNotNull { runCatching { decode(it.content) }.getOrNull() }
            .filter(matches)
            .filter(additionalCheck)
            .filter { verifyOperatorStamp(operatorKeys, message, operatorIndex(it), signature(it)) }
            .distinctBy(operatorIndex).sortedBy(operatorIndex).take(5).toList()
        if (valid.size < 5) return null
        return QuorumStamp(ByteArray(5) { operatorIndex(valid[it]).toByte() }, valid.map { signature(it).hexToBytes() })
    }
}

internal fun verifyOperatorStamp(operatorKeys: List<ByteArray>, message: ByteArray, operatorIndex: Int, signature: String): Boolean =
    runCatching {
        RosenSchnorr.verify(operatorKeys[operatorIndex], message, signature.hexToBytes())
    }.getOrDefault(false)
