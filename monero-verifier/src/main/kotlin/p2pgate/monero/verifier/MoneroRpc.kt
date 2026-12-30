package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * Monero daemon and wallet RPC (`specs/monero-implementation.md` §4-§5), behind
 * interfaces so tests drive the pipeline with fakes — no network access in any
 * test. The HTTP implementations below talk to `monerod` and
 * `monero-wallet-rpc` for proof verification and explicit live-test transfers.
 * Secrets and proof payloads are never written to logs.
 *
 * Monero version pinned to v0.18.4.x for deployment (§4.1).
 */

/** A transaction as the daemon's `get_transactions` reports it. */
class DaemonTx(
    val txHash: String,
    /** Inclusion height; null while the tx sits in the pool. */
    val blockHeight: Long?,
    val inPool: Boolean,
    /** The transaction's `unlock_time`; anything but 0 means its outputs may be locked. */
    val unlockTime: ULong,
    /** One-time output public keys, lowercase hex, in output order. */
    val outputKeys: List<String>,
    /** The view tag of each output, in output order; null for an output without one. */
    val viewTags: List<Int?> = List(outputKeys.size) { null },
    /** The transaction's `extra` field, which holds its public keys. */
    val extra: ByteArray = ByteArray(0),
)

class DaemonInfo(
    /** Current chain length as `get_info` reports it. */
    val height: Long,
    val targetHeight: Long,
)

class DaemonBlockHeader(
    val height: Long,
    /** Lowercase hex from the HTTP client, so hashes compare as text. */
    val hash: String,
)

/** A block as the daemon's `get_block` reports it: its hash and its transactions, read in one answer. */
class DaemonBlock(
    val height: Long,
    val hash: String,
    /** Hashes of every transaction in the block, the miner transaction included, lowercase hex. */
    val txHashes: List<String>,
)

/** The wallet's `check_tx_proof` verdict. [received] is unsigned 64-bit piconero. */
class TxProofResult(
    val good: Boolean,
    val inPool: Boolean,
    val received: ULong,
)

interface MoneroDaemonRpc {
    suspend fun getTransactions(txids: List<String>): List<DaemonTx>
    suspend fun getInfo(): DaemonInfo
    suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader

    /**
     * The block at [height] with its transaction list. Hash and list come from
     * one daemon answer, so a hash read here is the hash of a block that holds
     * the listed transactions, whatever the chain does between two calls.
     */
    suspend fun getBlockByHeight(height: Long): DaemonBlock
}

interface MoneroWalletRpc {
    suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult

    /** Liveness probe for `/v1/health`. */
    suspend fun getHeight(): Long
}

class MoneroRpcException(message: String) : Exception(message)

private val rpcJson = Json { ignoreUnknownKeys = true }

private fun JsonObject.requireResult(): JsonObject {
    this["error"]?.let { throw MoneroRpcException("monero RPC error: ${it.jsonObject["message"]?.jsonPrimitive?.content}") }
    return this["result"]?.jsonObject ?: throw MoneroRpcException("monero RPC response has no result")
}

/** What [parseDecodedTransaction] reads from a decoded transaction. */
internal class DecodedTransaction(
    val unlockTime: ULong,
    val outputKeys: List<String>,
    val viewTags: List<Int?>,
    val extra: ByteArray,
)

/**
 * Reads `unlock_time`, `extra` and the one-time output keys with their view
 * tags from the `as_json` text of `/get_transactions`. An output target is
 * `{"key": hex}` before the view-tag fork and
 * `{"tagged_key": {"key": hex, "view_tag": hex}}` after it. Anything else
 * fails closed: a transaction this code cannot read is not evidence.
 */
internal fun parseDecodedTransaction(asJson: String): DecodedTransaction {
    val tx = runCatching { rpcJson.parseToJsonElement(asJson).jsonObject }
        .getOrElse { throw MoneroRpcException("monero RPC returned an unreadable decoded transaction") }
    val unlockTime = (tx["unlock_time"] as? JsonPrimitive)?.content?.toULongOrNull()
        ?: throw MoneroRpcException("decoded transaction has no unlock_time")
    val outputs = tx["vout"] as? JsonArray ?: throw MoneroRpcException("decoded transaction has no outputs")
    if (outputs.isEmpty()) throw MoneroRpcException("decoded transaction has no outputs")
    val viewTags = ArrayList<Int?>(outputs.size)
    val keys = outputs.map { output ->
        val target = (output as? JsonObject)?.get("target") as? JsonObject
            ?: throw MoneroRpcException("decoded transaction output has no target")
        // Exactly one of the two known forms, and its key a JSON string.
        if (target.size != 1) throw MoneroRpcException("decoded transaction output has an unsupported target")
        val tagged = target["tagged_key"] as? JsonObject
        val keyElement = target["key"] ?: tagged?.get("key")
        val key = (keyElement as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw MoneroRpcException("decoded transaction output has an unsupported target")
        if (key.length != 64 || runCatching { hexToBytes(key) }.isFailure) throw MoneroRpcException("decoded transaction output key is malformed")
        viewTags += if (tagged == null) {
            null
        } else {
            // A tagged key is the key and its one-byte view tag, nothing else.
            val tag = (tagged["view_tag"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (tagged.size != 2 || tag == null || tag.length != 2) throw MoneroRpcException("decoded transaction output has an unsupported target")
            runCatching { hexToBytes(tag)[0].toInt() and 0xff }.getOrElse { throw MoneroRpcException("decoded transaction view tag is malformed") }
        }
        key.lowercase()
    }
    val extra = (tx["extra"] as? JsonArray ?: throw MoneroRpcException("decoded transaction has no extra")).map { element ->
        val value = (element as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
        if (value == null || value !in 0..255) throw MoneroRpcException("decoded transaction extra is malformed")
        value.toByte()
    }.toByteArray()
    return DecodedTransaction(unlockTime, keys, viewTags, extra)
}

/** `monerod` over HTTP: `json_rpc` methods plus the raw `/get_transactions` endpoint. */
class HttpMoneroDaemonRpc(
    private val baseUrl: String,
    private val client: HttpClient,
) : MoneroDaemonRpc {

    private suspend fun jsonRpc(method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "0")
            put("method", method)
            put("params", params)
        }
        val response = client.post("$baseUrl/json_rpc") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return rpcJson.parseToJsonElement(response.bodyAsText()).jsonObject.requireResult()
    }

    override suspend fun getTransactions(txids: List<String>): List<DaemonTx> {
        val body = buildJsonObject {
            putJsonArray("txs_hashes") { txids.forEach { add(JsonPrimitive(it)) } }
            put("decode_as_json", true)
            put("prune", false)
        }
        // /get_transactions is a raw HTTP RPC endpoint, not part of json_rpc.
        val response = client.post("$baseUrl/get_transactions") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val parsed = rpcJson.parseToJsonElement(response.bodyAsText()).jsonObject
        val list = parsed["txs"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return list.map { el ->
            val o = el.jsonObject
            val decoded = parseDecodedTransaction(
                o["as_json"]?.jsonPrimitive?.content ?: throw MoneroRpcException("monero RPC returned no decoded transaction"),
            )
            DaemonTx(
                txHash = o["tx_hash"]!!.jsonPrimitive.content,
                blockHeight = o["block_height"]?.jsonPrimitive?.long,
                inPool = o["in_pool"]?.jsonPrimitive?.boolean ?: false,
                unlockTime = decoded.unlockTime,
                outputKeys = decoded.outputKeys,
                viewTags = decoded.viewTags,
                extra = decoded.extra,
            )
        }
    }

    override suspend fun getInfo(): DaemonInfo {
        val result = jsonRpc("get_info")
        return DaemonInfo(
            height = result["height"]!!.jsonPrimitive.long,
            targetHeight = result["target_height"]?.jsonPrimitive?.long ?: result["height"]!!.jsonPrimitive.long,
        )
    }

    override suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader {
        val result = jsonRpc("get_block_header_by_height", buildJsonObject { put("height", height) })
        val header = result["block_header"]!!.jsonObject
        return DaemonBlockHeader(
            height = header["height"]!!.jsonPrimitive.long,
            hash = header["hash"]!!.jsonPrimitive.content.lowercase(),
        )
    }

    override suspend fun getBlockByHeight(height: Long): DaemonBlock {
        val result = jsonRpc("get_block", buildJsonObject { put("height", height) })
        val header = result["block_header"] as? JsonObject ?: throw MoneroRpcException("monero RPC returned no block header")
        val reported = (header["height"] as? JsonPrimitive)?.content?.toLongOrNull()
        if (reported != height) throw MoneroRpcException("monero RPC returned another block than the one asked for")
        val hash = (header["hash"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()
            ?: throw MoneroRpcException("monero RPC returned a block without a hash")
        fun hashOf(element: kotlinx.serialization.json.JsonElement?): String =
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.lowercase()
                ?: throw MoneroRpcException("monero RPC returned an unreadable transaction hash")
        // `tx_hashes` is left out of the answer for a block that holds only its miner transaction.
        val listed = when (val hashes = result["tx_hashes"]) {
            null -> emptyList()
            is JsonArray -> hashes.map { hashOf(it) }
            else -> throw MoneroRpcException("monero RPC returned an unreadable transaction list")
        }
        val miner = result["miner_tx_hash"]?.let { listOf(hashOf(it)) }.orEmpty()
        return DaemonBlock(height, hash, miner + listed)
    }
}

/** `monero-wallet-rpc` over HTTP; the open wallet holds no funds. */
class HttpMoneroWalletRpc(
    private val baseUrl: String,
    private val client: HttpClient,
) : MoneroWalletRpc {

    private suspend fun jsonRpc(method: String, params: JsonObject = buildJsonObject {}): JsonObject {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", "0")
            put("method", method)
            put("params", params)
        }
        val response = client.post("$baseUrl/json_rpc") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        return rpcJson.parseToJsonElement(response.bodyAsText()).jsonObject.requireResult()
    }

    override suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult {
        val result = jsonRpc(
            "check_tx_proof",
            buildJsonObject {
                put("txid", txid)
                put("address", address)
                put("message", message)
                put("signature", proof)
            },
        )
        return TxProofResult(
            good = result["good"]?.jsonPrimitive?.boolean ?: false,
            inPool = result["in_pool"]?.jsonPrimitive?.boolean ?: false,
            // received can exceed Long.MAX_VALUE in theory (supply in piconero);
            // parse from the raw JSON token as unsigned.
            received = result["received"]?.jsonPrimitive?.content?.toULongOrNull() ?: 0uL,
        )
    }

    suspend fun createAddress(accountIndex: Int = 0): String {
        val result = jsonRpc("create_address", buildJsonObject { put("account_index", accountIndex) })
        return result["address"]?.jsonPrimitive?.content
            ?: throw MoneroRpcException("monero RPC response has no address")
    }

    suspend fun transfer(address: String, amountPiconero: Long): String {
        require(amountPiconero > 0)
        val result = jsonRpc(
            "transfer",
            buildJsonObject {
                put("destinations", JsonArray(listOf(buildJsonObject {
                    put("address", address)
                    put("amount", amountPiconero)
                })))
                put("account_index", 0)
            },
        )
        return result["tx_hash"]?.jsonPrimitive?.content
            ?: throw MoneroRpcException("monero RPC response has no transaction hash")
    }

    override suspend fun getHeight(): Long = jsonRpc("get_height")["height"]!!.jsonPrimitive.long

    suspend fun getTxProof(txid: String, address: String, message: String): String {
        val result = jsonRpc(
            "get_tx_proof",
            buildJsonObject {
                put("txid", txid)
                put("address", address)
                put("message", message)
            },
        )
        return result["signature"]?.jsonPrimitive?.content
            ?: throw MoneroRpcException("monero RPC response has no proof signature")
    }
}
