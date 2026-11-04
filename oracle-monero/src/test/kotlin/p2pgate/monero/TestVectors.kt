package p2pgate.monero

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Loads the frozen Python-generated vector set from the test classpath. */
object TestVectors {

    val root: JsonObject by lazy {
        val stream = TestVectors::class.java.getResourceAsStream("/vectors/monero-vectors.json")
            ?: error("vectors/monero-vectors.json not found on the classpath")
        Json.parseToJsonElement(stream.readBytes().decodeToString()).jsonObject
    }

    fun section(name: String): List<JsonObject> =
        root.getValue(name).jsonArray.map { it.jsonObject }

    fun byName(section: String, name: String): JsonObject =
        section(section).first { it.str("name") == name }
}

internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.long(key: String): Long = getValue(key).jsonPrimitive.long

internal fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
    if (needle.size > size) return false
    for (i in 0..size - needle.size) {
        var match = true
        for (j in needle.indices) {
            if (this[i + j] != needle[j]) {
                match = false
                break
            }
        }
        if (match) return true
    }
    return false
}
