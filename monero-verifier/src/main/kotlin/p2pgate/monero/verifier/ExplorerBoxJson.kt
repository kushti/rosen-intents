package p2pgate.monero.verifier

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Box-list JSON → chain data. The explorer v1 API wraps boxes in
 * `{"items": [...]}`; the Ergo node's `/blockchain/box/unspent/...` endpoints
 * return a bare array. Accept both so [ExplorerErgoChain] and
 * [NodeErgoChain] share one converter.
 */
internal fun parseBoxList(body: String): List<ErgoBoxData> {
    val element = Json.parseToJsonElement(body)
    val array: JsonArray = when (element) {
        is JsonArray -> element
        is JsonObject -> element["items"]?.jsonArray
            ?: throw IllegalArgumentException("box list JSON has neither a top-level array nor an items array")
        else -> throw IllegalArgumentException("box list JSON must be an array or an object")
    }
    return array.map { it.jsonObject.toErgoBoxData() }
}

/**
 * Explorer v1 box JSON → chain data, shared by [ExplorerErgoChain] (the
 * poster's deployment [ErgoChain], §4.5) and the deploy CLI
 * (`phase-1-deployment.md` §1.2); R4 is kept as raw `Coll[Byte]` bytes (the
 * only register shape the oracle and funding boxes carry).
 */
internal fun kotlinx.serialization.json.JsonObject.toErgoBoxData(): ErgoBoxData {
    val registers = mutableMapOf<Int, ByteArray>()
    this["additionalRegisters"]?.jsonObject?.forEach { (name, value) ->
        val r = name.removePrefix("R").toIntOrNull() ?: return@forEach
        val serialized = value.jsonObject["serializedValue"]?.jsonPrimitive?.content
            ?: value.jsonPrimitive.content
        decodeCollBytes(serialized)?.let { registers[r] = it }
    }
    return ErgoBoxData(
        // api.ergoplatform.com v1 names the field `boxId`; accept `id` as the fallback.
        boxId = (this["boxId"] ?: this["id"] ?: throw IllegalArgumentException("explorer box JSON has neither boxId nor id"))
            .jsonPrimitive.content,
        transactionId = this["transactionId"]!!.jsonPrimitive.content,
        index = this["index"]!!.jsonPrimitive.long.toInt(),
        value = this["value"]!!.jsonPrimitive.long,
        creationHeight = this["creationHeight"]!!.jsonPrimitive.long.toInt(),
        ergoTreeHex = this["ergoTree"]!!.jsonPrimitive.content,
        tokens = this["assets"]?.jsonArray?.map {
            it.jsonObject["tokenId"]!!.jsonPrimitive.content to it.jsonObject["amount"]!!.jsonPrimitive.long
        } ?: emptyList(),
        registers = registers,
    )
}

/** Decodes a sigma-serialized Coll[Byte] constant (`0e` + VLQ length + bytes). */
internal fun decodeCollBytes(serialized: String): ByteArray? {
    val bytes = runCatching { hexToBytes(serialized) }.getOrNull() ?: return null
    if (bytes.size < 2 || bytes[0] != 0x0e.toByte()) return null
    var offset = 1
    var length = 0
    // VLQ (unsigned, 7 bits per byte, big-endian group order).
    while (true) {
        if (offset >= bytes.size) return null
        val b = bytes[offset].toInt() and 0xff
        offset++
        length = (length shl 7) or (b and 0x7f)
        if (b and 0x80 == 0) break
    }
    if (bytes.size - offset != length) return null
    return bytes.copyOfRange(offset, offset + length)
}
