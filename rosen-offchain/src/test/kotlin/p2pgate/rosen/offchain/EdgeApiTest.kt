package p2pgate.rosen.offchain

import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class EdgeApiTest {
    @Test
    fun `edge API authenticates and makes requests idempotent`() = testApplication {
        var calls = 0
        application { edgeApi("aggregator", "secret", { _, envelope -> calls++; envelope }, clockSeconds = { 110 }) }
        val client = createClient { install(ContentNegotiation) { json() } }
        val envelope = envelope("03".repeat(32))
        val unauthorized = client.post("/v1/aggregator/quotes") {
            contentType(ContentType.Application.Json)
            setBody(envelope)
        }
        assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
        repeat(2) {
            val response = client.post("/v1/aggregator/quotes") {
                header("Authorization", "Bearer secret")
                contentType(ContentType.Application.Json)
                setBody(envelope)
            }
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        }
        assertEquals(1, calls)
        val conflict = client.post("/v1/aggregator/quotes") {
            header("Authorization", "Bearer secret")
            contentType(ContentType.Application.Json)
            setBody(envelope.copy(body = JsonObject(mapOf("different" to JsonPrimitive(true)))))
        }
        assertEquals(HttpStatusCode.BadRequest, conflict.status)
        val conflictingHash = client.post("/v1/aggregator/quotes") {
            header("Authorization", "Bearer secret")
            contentType(ContentType.Application.Json)
            setBody(ProtocolEnvelope.create(envelope.deploymentId, envelope.traceId, envelope.requestId, envelope.messageType, JsonObject(mapOf("different" to JsonPrimitive(true))), envelope.sender, 100, 120))
        }
        assertEquals(HttpStatusCode.Conflict, conflictingHash.status)
    }

    private fun envelope(requestId: String) = ProtocolEnvelope.create("01".repeat(32), "02".repeat(32), requestId, MessageTypes.QUOTE_REQUEST, JsonObject(mapOf("asset" to JsonPrimitive("XMR"))), "user", 100, 120)
}
