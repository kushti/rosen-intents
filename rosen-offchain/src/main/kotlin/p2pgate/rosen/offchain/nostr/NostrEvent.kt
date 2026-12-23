package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

/** Nostr event model with canonical id computation, signing, parsing, and signature verification. */
@Serializable
data class NostrEvent(
    val id: String,
    val pubkey: String,
    @SerialName("created_at") val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String,
) {
    fun computeId(): String {
        val serialized = buildJsonArray {
            add(JsonPrimitive(0))
            add(JsonPrimitive(pubkey))
            add(JsonPrimitive(createdAt))
            add(JsonPrimitive(kind))
            add(JsonArray(tags.map { values -> JsonArray(values.map(::JsonPrimitive)) }))
            add(JsonPrimitive(content))
        }
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(Json.encodeToString(JsonArray.serializer(), serialized).encodeToByteArray()).toHex()
    }

    fun isUnsignedRumor(): Boolean = sig.isEmpty()

    fun tag(name: String): String? = tags.firstOrNull { it.firstOrNull() == name }?.getOrNull(1)

    fun verify(): Boolean {
        if (id != computeId() || sig.length != 128) return false
        return runCatching { Bip340.verify(pubkey.hexToBytes(), id.hexToBytes(), sig.hexToBytes()) }.getOrDefault(false)
    }

    fun json(): String = Json.encodeToString(serializer(), this)

    companion object {
        const val MAX_EVENT_BYTES = 256 * 1024

        fun unsigned(pubkey: ByteArray, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): NostrEvent {
            val template = NostrEvent("", pubkey.toHex(), createdAt, kind, tags, content, "")
            return template.copy(id = template.computeId())
        }

        fun sign(secret: BigInteger, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): NostrEvent {
            val rumor = unsigned(Bip340.publicKey(secret), createdAt, kind, tags, content)
            val signature = Bip340.sign(secret, rumor.id.hexToBytes()).toHex()
            return rumor.copy(sig = signature)
        }

        fun parse(text: String): NostrEvent {
            require(text.encodeToByteArray().size <= MAX_EVENT_BYTES) { "Nostr event is too large" }
            return Json.decodeFromString(serializer(), text)
        }
    }
}
