package p2pgate.rosen.monitor

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import p2pgate.rosen.trace.TraceFlowResponse
import p2pgate.rosen.trace.TraceSearchPage
import p2pgate.rosen.trace.TraceSummary

class TraceCollectorsTest {
    @Test
    fun `malformed trace ids do not stop the collection`() = runTest {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        val deal = fixture.store.allDeals().single()
        val traceId = "09".repeat(32)
        val page = TraceSearchPage(listOf("a/b", traceId).map { TraceSummary(it, deal.deploymentId, deal.dealId, 100, 100, 0, 0, 0, 0, complete = true) })
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/v1/traces" -> respond(Json.encodeToString(TraceSearchPage.serializer(), page))
                "/v1/traces/$traceId" -> respond(Json.encodeToString(TraceFlowResponse.serializer(), TraceFlowResponse(traceId, emptyList())))
                else -> respond("", HttpStatusCode.NotFound)
            }
        })
        val endpoint = ResolvedMonitorEndpoint(MonitorEndpointConfig("trace", "http://trace", "TRACE_TOKEN"), "read-token")
        TraceCollectors(fixture.store, listOf(endpoint), client, 1_000, 300) { 1_000L }.poll()
        assertEquals(listOf(traceId), fixture.store.traces().map { it.summary.traceId })
        assertTrue(fixture.store.runtimeSamples().all { it.healthy })
        client.close()
    }
}
