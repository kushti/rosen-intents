package p2pgate.rosen.evidence

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import java.util.Base64
import kotlinx.serialization.json.*

class JsonRpcException(message: String) : Exception(message)

class JsonRpcHttpClient(
    private val url: String,
    private val client: HttpClient,
    private val authorization: String? = null,
) {
    suspend fun call(method: String, params: JsonElement = JsonObject(emptyMap())): JsonElement {
        val response = client.post(url) {
            authorization?.let { header(HttpHeaders.Authorization, it) }
            contentType(ContentType.Application.Json)
            setBody(JsonObject(mapOf(
                "jsonrpc" to JsonPrimitive("2.0"),
                "id" to JsonPrimitive("rosen"),
                "method" to JsonPrimitive(method),
                "params" to params,
            )).toString())
        }
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        body["error"]?.takeIf { it != JsonNull }?.let { throw JsonRpcException(it.toString()) }
        return body["result"] ?: throw JsonRpcException("missing JSON-RPC result")
    }
}

object JsonRpcAuthorization {
    fun basic(username: String?, password: String?): String? {
        require((username == null) == (password == null)) { "RPC username and password must be configured together" }
        if (username == null) return null
        val token = Base64.getEncoder().encodeToString("$username:$password".encodeToByteArray())
        return "Basic $token"
    }

    fun bearer(token: String?): String? = token?.let { "Bearer $it" }
}
