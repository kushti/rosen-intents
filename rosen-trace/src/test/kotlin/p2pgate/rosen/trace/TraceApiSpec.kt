package p2pgate.rosen.trace

import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.get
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceRecord
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.offchain.traceMessage
import p2pgate.rosen.offchain.traceObservation

class TraceApiSpec {
    @Test
    fun `trace collector visualizes and exports every observation without private payload`() = testApplication {
        val store = InMemoryTraceStore()
        application { traceApi(store, "secret") }
        val client = createClient { install(ContentNegotiation) { json() } }
        val envelope = ProtocolEnvelope.create("01".repeat(32), "02".repeat(32), "03".repeat(32), MessageTypes.WATCH_REQUEST, JsonObject(mapOf("address" to JsonPrimitive("secret-address"))), "user", 100, 120)
        val message = traceMessage(envelope, "user", "vault", TraceTransport.HTTPS, "proofs", null, false)
        val records = listOf(
            TraceRecord(message, traceObservation(message, TracePhase.RECEIVE, "vault", "received", 100)),
            TraceRecord(message, traceObservation(message, TracePhase.VALIDATION, "vault", "validated", 101)),
            TraceRecord(message, traceObservation(message, TracePhase.COMPLETE, "vault", "completed", 102)),
        )
        records.forEach { record ->
            val response = client.post("/v1/trace") {
                header("Authorization", "Bearer secret")
                contentType(ContentType.Application.Json)
                setBody(record)
            }
            assertEquals(HttpStatusCode.Accepted, response.status)
        }
        assertEquals(3, store.load(envelope.traceId)?.messages?.get(message)?.size)
        val html = client.get("/trace/${envelope.traceId}").bodyAsText()
        assertTrue(html.contains("Actor sequence") && html.contains("Delivery and processing timeline") && html.contains("Deal state graph"))
        assertTrue(html.contains("[redacted]"))
        assertFalse(html.contains("secret-address"))
        val export = client.get("/v1/traces/${envelope.traceId}/export").bodyAsText().trim().lines()
        assertEquals(3, export.size)
        assertFalse(export.any { it.contains("secret-address") })
        val json = client.get("/v1/traces/${envelope.traceId}").bodyAsText()
        assertTrue(json.contains("WatchRequest"))
    }

    @Test
    fun `collector requires authentication`() = testApplication {
        application { traceApi(InMemoryTraceStore(), "secret") }
        assertEquals(HttpStatusCode.Unauthorized, client.post("/v1/trace").status)
    }
}
