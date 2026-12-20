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
)

class DaemonInfo(
    /** Current chain length as `get_info` reports it. */
    val height: Long,
    val targetHeight: Long,
)

class DaemonBlockHeader(
    val height: Long,
    val hash: String,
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
            put("decode_as_json", false)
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
            DaemonTx(
                txHash = o["tx_hash"]!!.jsonPrimitive.content,
                blockHeight = o["block_height"]?.jsonPrimitive?.long,
                inPool = o["in_pool"]?.jsonPrimitive?.boolean ?: false,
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
            hash = header["hash"]!!.jsonPrimitive.content,
        )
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
