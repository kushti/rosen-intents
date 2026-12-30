package p2pgate.rosen.monitor

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceObservation
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.trace.TraceFlowResponse
import p2pgate.rosen.trace.TraceMessageResponse
import p2pgate.rosen.trace.TraceSummary

class MonitorHtmlTest {
    private val markup = "<b>'\"&"
    private val escaped = "&lt;b&gt;&#39;&quot;&amp;"

    @Test
    fun `dashboard escapes the filter value and issue objects`() {
        val store = MonitorFixture().store
        val action = RuntimeSample(store.deploymentId, "operator", markup, "operator-action", 0, false, "{}")
        store.replaceRuntimeIssues(RuntimeIssueRules.evaluate(listOf(action), store.deploymentId, 1, 0, 1_000), 1, 0)
        val page = MonitorHtml.index(MonitorApplication(store), sourceAsset = markup)
        assertTrue(page.contains("value='$escaped'"))
        assertTrue(page.contains("<td>$escaped</td>"))
        assertFalse(page.contains("<b>"))
    }

    @Test
    fun `trace page escapes ids and hashes`() {
        val message = TraceMessage(
            "message", markup, "deployment", "deal", "request", null, "WatchRequest", sourceActor = "user", destinationActor = "service",
            transport = TraceTransport.HTTPS, payloadHash = markup, sentAt = 100,
        )
        val observation = TraceObservation("observation", "message", markup, TracePhase.RECEIVE, "service", TraceTransport.HTTPS, status = "received", recordedAt = 100)
        val page = MonitorHtml.trace("deployment", CachedTrace(
            "trace", TraceSummary(markup, "deployment", "deal", 100, 100, 1, 1, 0, 0, complete = false),
            TraceFlowResponse(markup, listOf(TraceMessageResponse(message, listOf(observation)))), 100,
        ))
        assertTrue(page.contains("<h1>Trace $escaped</h1>"))
        assertTrue(page.contains("<td>$escaped</td></tr>"))
        assertFalse(page.contains("<b>"))
    }
}
