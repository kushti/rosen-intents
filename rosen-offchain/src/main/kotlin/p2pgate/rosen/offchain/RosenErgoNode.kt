package p2pgate.rosen.offchain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.*
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Asynchronous Ergo node client for chain queries, mempool inspection, and transaction submission. */
class RosenErgoNode(
    private val baseUrl: String,
    apiKey: String? = null,
    private val client: HttpClient = HttpClient(CIO) {
        install(HttpTimeout) {
            requestTimeoutMillis = 180_000
            connectTimeoutMillis = 20_000
            socketTimeoutMillis = 180_000
        }
        install(HttpRequestRetry) {
            maxRetries = 5
            retryIf { request, response -> request.method == HttpMethod.Get && response.status.value >= 500 }
            retryOnExceptionIf { request, _ -> request.method == HttpMethod.Get }
            exponentialDelay()
        }
        defaultRequest {
            apiKey?.let { header("api_key", it) }
        }
    },
) : AutoCloseable {
    constructor(baseUrl: String, client: HttpClient) : this(baseUrl, null, client)

    suspend fun waitForUnspent(boxIds: List<String>, timeoutMs: Long = 120_000, pollMs: Long = 2_000): Map<String, JsonObject> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val boxes = boxIds.mapNotNull { id -> unspent(id) }
            if (boxes.size == boxIds.size) return boxes.associateBy { it.getValue("boxId").toString().trim('"') }
            delay(pollMs)
        }
        error("timed out waiting for ${boxIds.size} confirmed output boxes")
    }

    suspend fun info(): JsonObject = getJson("/info", "/info")!!.jsonObject

    suspend fun checkBoxIndexes(tokenId: String, address: String): Pair<Int, Int> {
        val tokenBoxes = getJson("/blockchain/box/unspent/byTokenId/$tokenId", "token box index")!!.jsonArray.size
        val addressBoxes = getJson("/blockchain/box/unspent/byAddress/$address", "address box index")!!.jsonArray.size
        return tokenBoxes to addressBoxes
    }

    suspend fun fullHeight(): Int = info().getValue("fullHeight").jsonPrimitive.content.toInt()

    suspend fun bestFullHeaderId(): String = info().getValue("bestFullHeaderId").jsonPrimitive.content

    suspend fun headerIdAtHeight(height: Int): String =
        getJson("/blocks/at/$height", "block lookup")!!.jsonArray.first().jsonPrimitive.content

    suspend fun headerById(headerId: String): JsonObject =
        getJson("/blocks/$headerId/header", "header lookup")!!.jsonObject

    suspend fun blockTransactions(headerId: String): JsonObject =
        getJson("/blocks/$headerId/transactions", "block transactions")!!.jsonObject

    suspend fun boxById(boxId: String): JsonObject {
        val confirmed = getJson("/blockchain/box/byId/$boxId", "box lookup", allowNotFound = true)
        if (confirmed == null) {
            return getJson("/transactions/unconfirmed/outputs/byBoxId/$boxId", "box lookup")!!.jsonObject
        }
        return confirmed.jsonObject
    }

    suspend fun utxoBoxById(boxId: String): JsonObject = getJson("/utxo/withPool/byId/$boxId").jsonObject

    suspend fun transactionById(transactionId: String): JsonObject? =
        getJson("/blockchain/transaction/byId/$transactionId", "transaction lookup", allowNotFound = true)?.jsonObject

    suspend fun unconfirmedTransactionById(transactionId: String): JsonObject? =
        getJson("/transactions/unconfirmed/byTransactionId/$transactionId", "unconfirmed transaction lookup", allowNotFound = true)?.jsonObject

    /**
     * All confirmed unspent boxes of [address], newest first, one page per request as the flow is collected.
     * Without a limit the node returns only five boxes, which anyone can fill by sending boxes to the address.
     * A box that arrives between two requests can make the flow repeat a box.
     */
    fun unspentByAddress(address: String): Flow<JsonObject> = flow {
        var offset = 0
        while (true) {
            val page = getJson(
                "/blockchain/box/unspent/byAddress/$address?offset=$offset&limit=$UNSPENT_PAGE_SIZE&sortDirection=desc",
                "address box lookup",
            )!!.jsonArray
            page.forEach { emit(it.jsonObject) }
            if (page.size < UNSPENT_PAGE_SIZE) break
            offset += page.size
        }
    }

    suspend fun unconfirmedInputByBoxId(boxId: String): JsonObject? =
        getJson("/transactions/unconfirmed/inputs/byBoxId/$boxId", "unconfirmed input lookup", allowNotFound = true)?.jsonObject

    suspend fun submitTransaction(transactionJson: String): String {
        val response = client.post("${baseUrl.trimEnd('/')}/transactions") {
            contentType(ContentType.Application.Json)
            setBody(transactionJson)
        }
        require(response.status == HttpStatusCode.OK) { "node transaction submission returned ${response.status}: ${response.bodyAsText()}" }
        return response.bodyAsText().trim().trim('"')
    }

    suspend fun getJson(path: String): JsonElement = getJson(path, path, includeErrorBody = true)!!

    private suspend fun getJson(
        path: String,
        description: String,
        allowNotFound: Boolean = false,
        includeErrorBody: Boolean = false,
    ): JsonElement? {
        val response = client.get("${baseUrl.trimEnd('/')}$path")
        if (allowNotFound && response.status == HttpStatusCode.NotFound) return null
        require(response.status == HttpStatusCode.OK) {
            val details = if (includeErrorBody) ": ${response.bodyAsText()}" else ""
            "node $description returned ${response.status}$details"
        }
        return Json.parseToJsonElement(response.bodyAsText())
    }

    suspend fun postJson(path: String, body: JsonElement): JsonElement {
        val response = client.post("${baseUrl.trimEnd('/')}$path") {
            timeout {
                requestTimeoutMillis = 180_000
                socketTimeoutMillis = 180_000
            }
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        require(response.status == HttpStatusCode.OK) { "node $path returned ${response.status}: ${response.bodyAsText()}" }
        return Json.parseToJsonElement(response.bodyAsText())
    }

    suspend fun unconfirmedOutputsByErgoTree(ergoTreeHex: String): JsonArray {
        return postJson("/transactions/unconfirmed/outputs/byErgoTree", JsonPrimitive(ergoTreeHex)).jsonArray
    }

    suspend fun unconfirmedOutputsByTokenId(tokenId: String): JsonArray =
        getJson("/transactions/unconfirmed/outputs/byTokenId/$tokenId", "unconfirmed token outputs")!!.jsonArray

    private suspend fun unspent(boxId: String): JsonObject? {
        val response = client.get("${baseUrl.trimEnd('/')}/utxo/withPool/byId/$boxId")
        if (response.status != HttpStatusCode.OK) return null
        return runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
    }

    override fun close() = client.close()

    private companion object {
        const val UNSPENT_PAGE_SIZE = 100
    }
}
