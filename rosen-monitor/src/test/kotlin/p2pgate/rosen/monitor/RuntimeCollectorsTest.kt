package p2pgate.rosen.monitor

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceObservation
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.trace.TraceFlowResponse
import p2pgate.rosen.trace.TraceMessageResponse
import p2pgate.rosen.trace.TraceSearchPage
import p2pgate.rosen.trace.TraceSummary

class RuntimeCollectorsTest {
    @Test
    fun `rejected read token is not a healthy service`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond("""{"ready":true,"reasons":[]}""")
                else -> respond("""{"error":"unauthorized"}""", HttpStatusCode.Unauthorized)
            }
        })
        val service = ResolvedMonitorEndpoint(MonitorEndpointConfig("service", "http://service", "SERVICE_TOKEN"), "wrong-token")
        RuntimeCollectors(fixture.store, listOf(service), emptyList(), client, 1_000) { 1_000_000L }.poll()
        assertEquals(listOf("service-status" to false), fixture.store.runtimeSamples().map { it.kind to it.healthy })
        client.close()
    }

    @Test
    fun `deal errors stay on the deal and unknown deals have no sample`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        listOf("f1", "f2", "f3").forEachIndexed { index, id ->
            fixture.addVault(id.repeat(32), 22 + 2 * index)
            fixture.commit(height = 23 + 2 * index, sourceVaultId = id.repeat(32))
        }
        val (otherService, failing, behindProxy, healthy) = fixture.store.allDeals().map { it.dealId }
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond("""{"ready":false,"reasons":["chain_sync_lag"]}""", HttpStatusCode.ServiceUnavailable)
                "/v1/service/status" -> respond("""{"databaseUp":true}""")
                "/v1/service/deals/$otherService" -> respond("""{"error":"unknown_deal"}""", HttpStatusCode.BadRequest)
                "/v1/service/deals/$failing" -> respond("""{"error":"internal_error"}""", HttpStatusCode.InternalServerError)
                "/v1/service/deals/$behindProxy" -> respond("<html>Bad Gateway</html>", HttpStatusCode.BadGateway)
                "/v1/service/deals/$healthy" -> respond("""{"pendingActions":[]}""")
                else -> error("unexpected ${request.url}")
            }
        })
        val service = ResolvedMonitorEndpoint(MonitorEndpointConfig("service", "http://service", "SERVICE_TOKEN"), "read-token")
        RuntimeCollectors(fixture.store, listOf(service), emptyList(), client, 1_000) { 1_000_000L }.poll()
        val samples = fixture.store.runtimeSamples()
        assertTrue(samples.single { it.kind == "service-status" }.payload.contains("chain_sync_lag"))
        assertEquals(
            mapOf(failing to false, behindProxy to false, healthy to true),
            samples.filter { it.kind == "service-deal" }.associate { it.objectId to it.healthy },
        )
        client.close()
    }

    @Test
    fun `earlier error of a deal ends when the service does not know the deal`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        var now = 1_000_000L
        var dealAnswer = HttpStatusCode.InternalServerError to "internal_error"
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/health/ready" -> respond("""{"ready":true,"reasons":[]}""")
                "/v1/service/status" -> respond("""{"databaseUp":true}""")
                else -> respond("""{"error":"${dealAnswer.second}"}""", dealAnswer.first)
            }
        })
        val service = ResolvedMonitorEndpoint(MonitorEndpointConfig("service", "http://service", "SERVICE_TOKEN"), "read-token")
        val collectors = RuntimeCollectors(fixture.store, listOf(service), emptyList(), client, 1_000) { now }
        fun activeIssues() = fixture.store.allIssues().filter { it.key.startsWith("runtime:") && it.active }.map { it.rule }
        collectors.poll()
        assertEquals(listOf("RUNTIME_UNHEALTHY"), activeIssues())

        dealAnswer = HttpStatusCode.BadRequest to "unknown_deal"
        now += 2_000
        collectors.poll()
        assertEquals(emptyList(), activeIssues())
        assertEquals(listOf("service-status"), fixture.store.runtimeSamples().map { it.kind })
        client.close()
    }

    @Test
    fun `runtime collectors retain pending action age and flag it stuck`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        val commit = fixture.commit()
        val dealId = fixture.store.allDeals().single().dealId
        var now = 1_000_000L
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/health/ready" -> """{"ready":true,"reasons":[]}"""
                "/v1/service/status" -> """{"databaseUp":true,"chainHeight":21,"nodeHeight":21}"""
                "/v1/service/deals/$dealId" -> """{"dealId":"$dealId","found":true,"confirmedState":"ACTIVE","pendingActions":[]}"""
                "/v1/operator/status" -> """{"databaseUp":true,"chainHeight":21,"nodeHeight":21}"""
                "/v1/operator/actions" -> """[{"id":"action-1","type":"COMMIT","state":"BROADCAST","createdAt":1,"updatedAt":1}]"""
                else -> error("unexpected ${request.url}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = HttpClient(engine)
        val service = ResolvedMonitorEndpoint(MonitorEndpointConfig("service", "http://service", "SERVICE_TOKEN"), "read-token")
        val operator = ResolvedMonitorEndpoint(MonitorEndpointConfig("operator", "http://operator", "OPERATOR_TOKEN"), "read-token")
        val collectors = RuntimeCollectors(fixture.store, listOf(service), listOf(operator), client, 1_000) { now }
        collectors.poll()
        assertFalse(fixture.store.allIssues().any { it.rule == "ACTION_STUCK" && it.active })
        now += 2_000
        collectors.poll()
        assertTrue(fixture.store.allIssues().any { it.rule == "ACTION_STUCK" && it.active && it.objectId == "action-1" })
        assertTrue(fixture.store.runtimeSamples(dealId).any { it.kind == "service-deal" })
        assertEquals(commit.height.toLong(), fixture.store.deal(dealId)?.commitHeight)
        client.close()
    }

    @Test
    fun `closed deals leave no stale or stuck runtime issue`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.sourceReport()
        val dealId = fixture.store.allDeals().single().dealId
        var now = 1_000_000L
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/health/ready" -> """{"ready":true,"reasons":[]}"""
                "/v1/service/status" -> """{"databaseUp":true}"""
                "/v1/service/deals/$dealId" -> """{"dealId":"$dealId","confirmedState":"USER_PAID","pendingActions":[{"id":"merge","type":"SERVICE_MERGE","state":"BROADCAST"}]}"""
                else -> error("unexpected ${request.url}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = HttpClient(engine)
        val service = ResolvedMonitorEndpoint(MonitorEndpointConfig("service", "http://service", "SERVICE_TOKEN"), "read-token")
        val collectors = RuntimeCollectors(fixture.store, listOf(service), emptyList(), client, 1_000) { now }
        collectors.poll()
        now += 2_000
        collectors.poll()
        assertTrue(fixture.store.allIssues().any { it.rule == "ACTION_STUCK" && it.active && it.dealId == dealId })

        fixture.serviceMerge()
        now += 2_000
        collectors.poll()
        assertFalse(fixture.store.allIssues().any { it.key.startsWith("runtime:") && it.active })
        assertEquals(listOf("service-status"), fixture.store.runtimeSamples().map { it.kind })
        client.close()
    }

    @Test
    fun `trace collector discovers redacts and diagnoses incomplete flow`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        val deal = fixture.store.allDeals().single()
        val traceId = "09".repeat(32)
        val message = TraceMessage(
            "message-1", traceId, deal.deploymentId, deal.dealId, "request-1", null, "WatchRequest",
            sourceActor = "user", destinationActor = "service", transport = TraceTransport.HTTPS,
            payloadHash = "hash", payload = "secret-payload", sentAt = 100,
        )
        val observation = TraceObservation("observation-1", message.messageId, traceId, TracePhase.RECEIVE, "service", TraceTransport.HTTPS, status = "received", recordedAt = 100)
        val summary = TraceSummary(traceId, deal.deploymentId, deal.dealId, 100, 100, 1, 1, 0, 0, complete = false)
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/v1/traces" -> kotlinx.serialization.json.Json.encodeToString(TraceSearchPage.serializer(), TraceSearchPage(listOf(summary)))
                "/v1/traces/$traceId" -> kotlinx.serialization.json.Json.encodeToString(TraceFlowResponse.serializer(), TraceFlowResponse(traceId, listOf(TraceMessageResponse(message, listOf(observation)))))
                else -> error("unexpected ${request.url}")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val client = HttpClient(engine)
        val endpoint = ResolvedMonitorEndpoint(MonitorEndpointConfig("trace", "http://trace", "TRACE_TOKEN"), "read-token")
        TraceCollectors(fixture.store, listOf(endpoint), client, 1_000, 300) { 1_000_000 }.poll()
        val cached = assertNotNull(fixture.store.trace("trace", traceId))
        assertEquals(deal.dealId, cached.summary.dealId)
        assertEquals(null, cached.flow.messages.single().message.payload)
        assertTrue(fixture.store.allIssues().any { it.rule == "TRACE_FLOW_DIAGNOSTIC" && it.active && it.dealId == deal.dealId })
        client.close()
    }

    @Test
    fun `trace collector issue resolves when the endpoint is back`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        var status = HttpStatusCode.ServiceUnavailable
        val client = HttpClient(MockEngine { respond("""{"items":[]}""", status) })
        val endpoint = ResolvedMonitorEndpoint(MonitorEndpointConfig("trace", "http://trace", "TRACE_TOKEN"), "read-token")
        val collectors = TraceCollectors(fixture.store, listOf(endpoint), client, 1_000, 300) { 1_000L }
        collectors.poll()
        assertTrue(fixture.store.runtimeSamples().isEmpty())

        fixture.commit()
        collectors.poll()
        assertTrue(fixture.store.allIssues().single { it.rule == "RUNTIME_UNHEALTHY" }.active)
        status = HttpStatusCode.OK
        collectors.poll()
        assertFalse(fixture.store.allIssues().single { it.rule == "RUNTIME_UNHEALTHY" }.active)
        assertEquals(true, fixture.store.overview().runtimeHealthy)
        client.close()
    }
}
