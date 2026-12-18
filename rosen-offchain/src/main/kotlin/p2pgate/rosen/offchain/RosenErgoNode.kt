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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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

    suspend fun info(): JsonObject {
        val response = client.get("${baseUrl.trimEnd('/')}/info")
        require(response.status == HttpStatusCode.OK) { "node /info returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun checkBoxIndexes(tokenId: String, address: String): Pair<Int, Int> {
        val byToken = client.get("${baseUrl.trimEnd('/')}/blockchain/box/unspent/byTokenId/$tokenId")
        require(byToken.status == HttpStatusCode.OK) { "token box index returned ${byToken.status}" }
        val byAddress = client.get("${baseUrl.trimEnd('/')}/blockchain/box/unspent/byAddress/$address")
        require(byAddress.status == HttpStatusCode.OK) { "address box index returned ${byAddress.status}" }
        val tokenBoxes = Json.parseToJsonElement(byToken.bodyAsText()).jsonArray.size
        val addressBoxes = Json.parseToJsonElement(byAddress.bodyAsText()).jsonArray.size
        return tokenBoxes to addressBoxes
    }

    suspend fun fullHeight(): Int = info().getValue("fullHeight").jsonPrimitive.content.toInt()

    suspend fun headerIdAtHeight(height: Int): String {
        val response = client.get("${baseUrl.trimEnd('/')}/blocks/at/$height")
        require(response.status == HttpStatusCode.OK) { "node block lookup returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray.first().jsonPrimitive.content
    }

    suspend fun blockTransactions(headerId: String): JsonObject {
        val response = client.get("${baseUrl.trimEnd('/')}/blocks/$headerId/transactions")
        require(response.status == HttpStatusCode.OK) { "node block transactions returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun boxById(boxId: String): JsonObject {
        val response = client.get("${baseUrl.trimEnd('/')}/blockchain/box/byId/$boxId")
        if (response.status == HttpStatusCode.NotFound) {
            val unconfirmed = client.get("${baseUrl.trimEnd('/')}/transactions/unconfirmed/outputs/byBoxId/$boxId")
            require(unconfirmed.status == HttpStatusCode.OK) { "node box lookup returned ${unconfirmed.status}" }
            return Json.parseToJsonElement(unconfirmed.bodyAsText()).jsonObject
        }
        require(response.status == HttpStatusCode.OK) { "node box lookup returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun utxoBoxById(boxId: String): JsonObject = getJson("/utxo/withPool/byId/$boxId").jsonObject

    suspend fun transactionById(transactionId: String): JsonObject? {
        val response = client.get("${baseUrl.trimEnd('/')}/blockchain/transaction/byId/$transactionId")
        if (response.status == HttpStatusCode.NotFound) return null
        require(response.status == HttpStatusCode.OK) { "node transaction lookup returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun unspentByAddress(address: String): kotlinx.serialization.json.JsonArray {
        val response = client.get("${baseUrl.trimEnd('/')}/blockchain/box/unspent/byAddress/$address")
        require(response.status == HttpStatusCode.OK) { "node address box lookup returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray
    }

    suspend fun unconfirmedInputByBoxId(boxId: String): JsonObject? {
        val response = client.get("${baseUrl.trimEnd('/')}/transactions/unconfirmed/inputs/byBoxId/$boxId")
        if (response.status == HttpStatusCode.NotFound) return null
        require(response.status == HttpStatusCode.OK) { "node unconfirmed input lookup returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun submitTransaction(transactionJson: String): String {
        val response = client.post("${baseUrl.trimEnd('/')}/transactions") {
            contentType(ContentType.Application.Json)
            setBody(transactionJson)
        }
        require(response.status == HttpStatusCode.OK) { "node transaction submission returned ${response.status}: ${response.bodyAsText()}" }
        return response.bodyAsText().trim().trim('"')
    }

    suspend fun getJson(path: String): JsonElement {
        val response = client.get("${baseUrl.trimEnd('/')}$path")
        require(response.status == HttpStatusCode.OK) { "node $path returned ${response.status}: ${response.bodyAsText()}" }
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

    suspend fun unconfirmedOutputsByTokenId(tokenId: String): kotlinx.serialization.json.JsonArray {
        val response = client.get("${baseUrl.trimEnd('/')}/transactions/unconfirmed/outputs/byTokenId/$tokenId")
        require(response.status == HttpStatusCode.OK) { "node unconfirmed token outputs returned ${response.status}" }
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray
    }

    private suspend fun unspent(boxId: String): JsonObject? {
        val response = client.get("${baseUrl.trimEnd('/')}/utxo/withPool/byId/$boxId")
        if (response.status != HttpStatusCode.OK) return null
        return runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
    }

    override fun close() = client.close()
}
