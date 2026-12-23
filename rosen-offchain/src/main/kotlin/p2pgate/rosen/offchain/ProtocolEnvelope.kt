package p2pgate.rosen.offchain

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import p2pgate.dealprotocol.Blake2b256

object MessageTypes {
    const val QUOTE_REQUEST = "QuoteRequest"
    const val QUOTE = "Quote"
    const val DEAL_PROPOSAL = "DealProposal"
    const val SERVICE_TERMS_SIGNATURE = "ServiceTermsSignature"
    const val PRE_DEAL_STAMP_REQUEST = "PreDealStampRequest"
    const val WATCH_REQUEST = "WatchRequest"
    const val WATCH_RESPONSE = "WatchResponse"
    const val PAYMENT_STAMP_REQUEST = "PaymentStampRequest"
    const val ERROR = "ProtocolError"
    const val STATUS = "StatusResponse"
}

object RosenEventKinds {
    const val PRE_DEAL_STAMP = 7100
    const val PAYMENT_STAMP = 7101
    const val DISSOLVE_STAMP = 7104
    const val DEAL_HINT = 7102
    const val EVIDENCE = 7103
    const val SERVICE_CATALOG = 37100
    const val VAULT_CATALOG = 37101
    const val POOL_CATALOG = 37102
    const val OPERATOR_CATALOG = 37103
    const val GIFT_WRAP = 1059
    const val EPHEMERAL_GIFT_WRAP = 21059
    const val SEAL = 13
}

/** Canonical, expiring envelope for Rosen protocol messages and optional signatures. */
@Serializable
data class ProtocolEnvelope(
    val version: Int = 1,
    val deploymentId: String,
    val traceId: String,
    val requestId: String,
    val parentMessageId: String? = null,
    val messageType: String,
    val body: JsonObject,
    val bodyHash: String,
    val sender: String,
    val sentAt: String,
    val expiresAt: String,
    val signature: String? = null,
) {
    fun canonicalBodyBytes(): ByteArray = CanonicalJson.encode(body)
    fun canonicalUnsignedBytes(): ByteArray = CanonicalJson.encode(JsonObject(toMutableMap().apply { remove("signature") }))
    fun expectedBodyHash(): String = Blake2b256.digest(canonicalBodyBytes()).toHex()

    fun validate(clockSeconds: Long? = null) {
        require(version == 1) { "unsupported envelope version $version" }
        require(deploymentId.length == 64 && traceId.length == 64 && requestId.length == 64) { "invalid identifier length" }
        deploymentId.hexToBytes()
        traceId.hexToBytes()
        requestId.hexToBytes()
        require(messageType.isNotBlank() && sender.isNotBlank()) { "message type and sender are required" }
        val sent = sentAt.toLongOrNull() ?: throw IllegalArgumentException("sentAt must be a decimal integer")
        val expires = expiresAt.toLongOrNull() ?: throw IllegalArgumentException("expiresAt must be a decimal integer")
        require(sent >= 0 && expires > sent) { "invalid envelope lifetime" }
        require(bodyHash == expectedBodyHash()) { "body hash mismatch" }
        if (clockSeconds != null) require(clockSeconds < expires) { "expired envelope" }
    }

    private fun toMutableMap(): MutableMap<String, JsonElement> = mutableMapOf(
        "version" to JsonPrimitive(version),
        "deploymentId" to JsonPrimitive(deploymentId),
        "traceId" to JsonPrimitive(traceId),
        "requestId" to JsonPrimitive(requestId),
        "messageType" to JsonPrimitive(messageType),
        "body" to body,
        "bodyHash" to JsonPrimitive(bodyHash),
        "sender" to JsonPrimitive(sender),
        "sentAt" to JsonPrimitive(sentAt),
        "expiresAt" to JsonPrimitive(expiresAt),
    ).also { parentMessageId?.let { value -> it["parentMessageId"] = JsonPrimitive(value) } }

    companion object {
        fun create(
            deploymentId: String,
            traceId: String,
            requestId: String,
            messageType: String,
            body: JsonObject,
            sender: String,
            sentAt: Long,
            expiresAt: Long,
            parentMessageId: String? = null,
        ): ProtocolEnvelope {
            val hash = Blake2b256.digest(CanonicalJson.encode(body)).toHex()
            return ProtocolEnvelope(
                version = 1,
                deploymentId = deploymentId,
                traceId = traceId,
                requestId = requestId,
                parentMessageId = parentMessageId,
                messageType = messageType,
                body = body,
                bodyHash = hash,
                sender = sender,
                sentAt = sentAt.toString(),
                expiresAt = expiresAt.toString(),
            )
        }
    }
}

/** Produces deterministic JSON with recursively sorted object keys for hashing and signing. */
object CanonicalJson {
    private val json = Json

    fun encode(element: JsonElement): ByteArray = json.encodeToString(JsonElement.serializer(), sort(element)).encodeToByteArray()
    fun canonicalText(element: JsonElement): String = encode(element).decodeToString()
    fun parse(text: String): JsonElement = sort(Json.parseToJsonElement(text))

    private fun sort(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associate { it.key to sort(it.value) })
        is JsonArray -> JsonArray(element.map(::sort))
        else -> element
    }
}

fun ProtocolEnvelope.sign(secret: java.math.BigInteger): ProtocolEnvelope {
    validate()
    val signature = RosenSchnorr.sign(secret, "RIO1".encodeToByteArray() + canonicalUnsignedBytes())
    return copy(signature = signature.toHex())
}

fun ProtocolEnvelope.verifySignature(publicKey: ByteArray): Boolean {
    val signatureHex = signature ?: return false
    if (runCatching { validate() }.isFailure) return false
    val signatureBytes = runCatching { signatureHex.hexToBytes() }.getOrElse { return false }
    return RosenSchnorr.verify(publicKey, "RIO1".encodeToByteArray() + canonicalUnsignedBytes(), signatureBytes)
}
