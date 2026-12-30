package p2pgate.rosen.monitor

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import p2pgate.rosen.trace.TraceFlowResponse
import p2pgate.rosen.trace.TraceSearchPage
import p2pgate.rosen.trace.TraceSummary
import p2pgate.rosen.trace.redactTraceText

class TraceCollectors(
    private val store: MonitorStore,
    private val endpoints: List<ResolvedMonitorEndpoint>,
    private val client: HttpClient,
    private val staleAfterMs: Long,
    private val missingTraceGraceSeconds: Long,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun poll() {
        endpoints.forEach { endpoint ->
            try {
                val deals = store.allDeals()
                deals.forEach { deal -> collectDeal(endpoint, deal) }
                // Without deals no request was made, so nothing is known about the endpoint.
                if (deals.isNotEmpty()) recordCollector(endpoint, true, JsonObject(emptyMap()))
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                recordCollector(endpoint, false, JsonObject(mapOf("error" to JsonPrimitive("unavailable"))))
            }
        }
        store.replaceRuntimeIssues(RuntimeIssueRules.evaluate(store.runtimeSamples(), store.deploymentId, store.cursorHeight().toLong(), clock(), staleAfterMs), store.cursorHeight().toLong(), clock())
    }

    private fun recordCollector(endpoint: ResolvedMonitorEndpoint, healthy: Boolean, payload: JsonObject) =
        store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, store.deploymentId, "trace-collector", clock(), healthy, payload.toString()))

    private suspend fun collectDeal(endpoint: ResolvedMonitorEndpoint, deal: MonitoredDeal) {
        val summaries = mutableListOf<TraceSummary>()
        var cursor: String? = null
        var pages = 0
        do {
            val path = StringBuilder("/v1/traces?dealId=${deal.dealId}&deploymentId=${deal.deploymentId}&limit=100")
            cursor?.let { path.append("&cursor=$it") }
            val page = get(endpoint, path.toString(), TraceSearchPage.serializer(), json)
            summaries += page.items.filter { traceIdFormat.matches(it.traceId) }
            cursor = page.nextCursor
            pages++
        } while (cursor != null && pages < 100)
        summaries.distinctBy { it.traceId }.forEach { summary ->
            val flow = get(endpoint, "/v1/traces/${summary.traceId}?redacted=true", TraceFlowResponse.serializer(), json).redacted()
            store.putTrace(CachedTrace(endpoint.config.name, summary, flow, clock()))
            val inactiveFor = clock() / 1000 - summary.lastActivityAt
            val diagnostic = summary.errorCount > 0 || summary.retryCount > 0 || (!summary.complete && inactiveFor > missingTraceGraceSeconds)
            store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, summary.traceId, "trace-diagnostics", clock(), !diagnostic,
                JsonObject(mapOf(
                    "traceId" to JsonPrimitive(summary.traceId),
                    "complete" to JsonPrimitive(summary.complete),
                    "errors" to JsonPrimitive(summary.errorCount),
                    "retries" to JsonPrimitive(summary.retryCount),
                )).toString(), dealId = deal.dealId))
        }
        val graceElapsed = clock() / 1000 - deal.signedAt > missingTraceGraceSeconds
        store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, deal.dealId, "trace-collection", clock(), summaries.isNotEmpty() || !graceElapsed,
            JsonObject(mapOf("traces" to JsonPrimitive(summaries.size))).toString()))
    }

    private fun TraceFlowResponse.redacted(): TraceFlowResponse = copy(messages = messages.map { message ->
        message.copy(
            message = message.message.copy(payload = null),
            observations = message.observations.map { it.copy(error = it.error?.let(::redactTraceText)) },
        )
    })

    private suspend fun <T> get(endpoint: ResolvedMonitorEndpoint, path: String, serializer: kotlinx.serialization.KSerializer<T>, json: Json): T {
        val response = client.get(endpoint.config.url.trimEnd('/') + path) {
            header("Authorization", "Bearer ${endpoint.readToken}")
        }
        if (!response.status.isSuccess()) error("trace request failed")
        return json.decodeFromString(serializer, response.bodyAsText())
    }

    private companion object {
        /** 32-byte hex. A Nostr event can carry any other `trace` tag, and the id becomes part of a request path. */
        val traceIdFormat = Regex("[0-9a-fA-F]{64}")
    }
}
