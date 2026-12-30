package p2pgate.rosen.monitor

import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceRecord
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.offchain.traceMessage
import p2pgate.rosen.offchain.traceObservation
import p2pgate.rosen.trace.InMemoryTraceStore
import p2pgate.rosen.trace.traceApi

class MonitorApiTest {
    @Test
    fun `history traces statistics issues and visualization work end to end`() = runTest {
        val settled = MonitorFixture()
        settled.bootstrap()
        settled.commit()
        settled.sourceReport()
        settled.serviceMerge()
        val disputed = MonitorFixture(InMemoryMonitorStore(testMonitorManifest().copy(deploymentId = ByteArray(32) { 5 }), 1))
        disputed.bootstrap()
        disputed.commit()
        disputed.openDispute(0, 141)
        val deal = settled.store.allDeals().single()
        val traceStore = InMemoryTraceStore()
        val monitor = MonitorApplication(mapOf(settled.store.deploymentId to settled.store, disputed.store.deploymentId to disputed.store))

        testApplication {
            application {
                monitorApi(monitor, "monitor-read-token")
                traceApi(traceStore, "trace-ingest-token", "trace-read-token")
            }
            val client = createClient { install(ContentNegotiation) { json() } }
            val envelope = ProtocolEnvelope.create(deal.deploymentId, "02".repeat(32), "03".repeat(32), MessageTypes.WATCH_REQUEST,
                kotlinx.serialization.json.JsonObject(mapOf("dealId" to kotlinx.serialization.json.JsonPrimitive(deal.dealId))), "user", 100, 1000)
            val message = traceMessage(envelope, "user", "service", TraceTransport.HTTPS, "proofs", "secret-payload", false)
            val record = TraceRecord(message, traceObservation(message, TracePhase.COMPLETE, "service", "completed", 101))
            assertEquals(HttpStatusCode.Accepted, client.post("/v1/trace") {
                header("Authorization", "Bearer trace-ingest-token")
                contentType(ContentType.Application.Json)
                setBody(record)
            }.status)
            val endpoint = ResolvedMonitorEndpoint(MonitorEndpointConfig("trace", "http://localhost", "TRACE_READ"), "trace-read-token")
            TraceCollectors(settled.store, listOf(endpoint), client, 30_000, 300).poll()
            assertTrue(settled.store.traces().isNotEmpty(), settled.store.runtimeSamples().toString())

            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/monitor/deals").status)
            val deals = client.get("/v1/monitor/deals?limit=10") { header("Authorization", "Bearer monitor-read-token") }
            assertEquals(HttpStatusCode.OK, deals.status)
            assertTrue(deals.bodyAsText().contains(deal.dealId))
            val details = client.get("/v1/monitor/deals/${deal.dealId}?deploymentId=${deal.deploymentId}") {
                header("Authorization", "Bearer monitor-read-token")
            }.bodyAsText()
            assertTrue(details.contains("SETTLED"))
            assertTrue(details.contains(message.traceId))
            assertFalse(details.contains("secret-payload"))
            val disputedDetails = client.get("/v1/monitor/deals/${disputed.store.allDeals().single().dealId}?deploymentId=${disputed.store.deploymentId}") {
                header("Authorization", "Bearer monitor-read-token")
            }.bodyAsText()
            assertTrue(disputedDetails.contains("OPEN_DISPUTE"))
            val trace = client.get("/v1/monitor/traces/${message.traceId}?deploymentId=${deal.deploymentId}") {
                header("Authorization", "Bearer monitor-read-token")
            }.bodyAsText()
            assertFalse(trace.contains("secret-payload"))
            val dashboard = client.get("/").bodyAsText()
            assertTrue(dashboard.contains("Rosen protocol monitor"))
            assertTrue(dashboard.contains("background:#000;color:#00ff66"))
            assertTrue(dashboard.contains("<a href='/traces'>Traces</a>"))
            val settledOnly = client.get("/?state=SETTLED&sourceAsset=").bodyAsText()
            val activeDeal = disputed.store.allDeals().single()
            assertTrue(settledOnly.contains("/deals/${deal.deploymentId}/${deal.dealId}'>${deal.dealId}</a>"))
            assertFalse(settledOnly.contains("/deals/${activeDeal.deploymentId}/${activeDeal.dealId}'>${activeDeal.dealId}</a>"))
            val tracesPage = client.get("/traces").bodyAsText()
            assertTrue(tracesPage.contains("Rosen traces"))
            assertTrue(tracesPage.contains(message.traceId))
            assertTrue(tracesPage.contains("/deals/${deal.deploymentId}/${deal.dealId}"))
            val dealPage = client.get("/deals/${deal.deploymentId}/${deal.dealId}").bodyAsText()
            assertTrue(dealPage.contains("Combined chain and off-chain timeline"))
            val tracePage = client.get("/traces/${deal.deploymentId}/${message.traceId}").bodyAsText()
            assertTrue(tracePage.contains("Actor flow graph"))
            assertTrue(tracePage.contains("Phase timeline and latency"))
            val deploymentPage = client.get("/?deployment=${deal.deploymentId}").bodyAsText()
            assertTrue(deploymentPage.contains("<input type='hidden' name='deployment' value='${deal.deploymentId}'>"))
            assertTrue(deploymentPage.contains(deal.dealId))
            assertFalse(deploymentPage.contains(disputed.store.deploymentId))
            assertEquals(HttpStatusCode.BadRequest, client.get("/?deployment=unknown").status)
            val readiness = client.get("/health/ready")
            assertEquals(HttpStatusCode.OK, readiness.status)
            assertTrue(readiness.bodyAsText().contains("\"ready\":true"))
            val metrics = client.get("/metrics").bodyAsText()
            assertTrue(metrics.contains("rosen_monitor_deals"))
            assertFalse(metrics.contains(deal.dealId))
            assertFalse(metrics.contains(message.traceId))
        }
    }
}
