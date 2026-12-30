package p2pgate.rosen.monitor

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class ResolvedMonitorEndpoint(val config: MonitorEndpointConfig, val readToken: String)

class RuntimeCollectors(
    private val store: MonitorStore,
    private val services: List<ResolvedMonitorEndpoint>,
    private val operators: List<ResolvedMonitorEndpoint>,
    private val client: HttpClient,
    private val staleAfterMs: Long,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val unavailablePayload = JsonObject(mapOf("error" to JsonPrimitive("unavailable")))

    suspend fun poll() {
        services.forEach { endpoint -> pollService(endpoint) }
        operators.forEach { endpoint -> pollOperator(endpoint) }
        removeClosedDealSamples()
        store.replaceRuntimeIssues(RuntimeIssueRules.evaluate(store.runtimeSamples(), store.deploymentId, store.cursorHeight().toLong(), clock(), staleAfterMs), store.cursorHeight().toLong(), clock())
    }

    /** Services are polled for open deals only, so the last sample of a closed deal would stay stale forever. */
    private fun removeClosedDealSamples() {
        val openDeals = store.allDeals().filter { it.currentBoxId != null }.mapTo(mutableSetOf()) { it.dealId }
        store.runtimeSamples().filter { it.kind == "service-deal" && it.objectId !in openDeals }.forEach(store::removeRuntimeSample)
    }

    private suspend fun pollService(endpoint: ResolvedMonitorEndpoint) {
        val now = clock()
        try {
            val ready = getObject(endpoint, "/health/ready", authenticated = false)
            val status = getObject(endpoint, "/v1/service/status")
            val healthy = ready["ready"]?.jsonPrimitive?.content?.toBoolean() == true &&
                status["databaseUp"]?.jsonPrimitive?.content?.toBoolean() != false
            val payload = JsonObject(mapOf("ready" to ready, "status" to status))
            store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, store.deploymentId, "service-status", now, healthy, payload.toString()))
            store.allDeals().filter { it.currentBoxId != null }.forEach { deal ->
                val previous = store.runtimeSamples(deal.dealId).firstOrNull { it.source == endpoint.config.name && it.kind == "service-deal" }
                val response = request(endpoint, "/v1/service/deals/${deal.dealId}")
                val body = response.bodyAsText()
                val parsed = runCatching { json.parseToJsonElement(body).jsonObject }
                val dealStatus = if (response.status.isSuccess()) parsed.getOrThrow() else parsed.getOrDefault(unavailablePayload)
                // Every service is asked about every open deal and answers unknown_deal for those of the others.
                // A sample from an earlier answer, such as a temporary error, would never be refreshed again.
                if ((dealStatus["error"] as? JsonPrimitive)?.content == "unknown_deal") {
                    previous?.let(store::removeRuntimeSample)
                    return@forEach
                }
                val failed = !response.status.isSuccess() ||
                    dealStatus["pendingActions"]?.toString()?.contains("\"state\":\"FAILED\"") == true
                val enriched = withPendingSince(dealStatus, previous, clock())
                store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, deal.dealId, "service-deal", clock(), !failed, enriched.toString()))
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            unavailable(endpoint, "service-status", now)
        }
    }

    private suspend fun pollOperator(endpoint: ResolvedMonitorEndpoint) {
        val now = clock()
        try {
            val ready = getObject(endpoint, "/health/ready", authenticated = false)
            val status = getObject(endpoint, "/v1/operator/status")
            val healthy = ready["ready"]?.jsonPrimitive?.content?.toBoolean() == true &&
                status["databaseUp"]?.jsonPrimitive?.content?.toBoolean() != false
            store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, store.deploymentId, "operator-status", now, healthy,
                JsonObject(mapOf("ready" to ready, "status" to status)).toString()))
            var offset = 0
            var pages = 0
            do {
                val actions = getArray(endpoint, "/v1/operator/actions?limit=100&offset=$offset")
                actions.forEach { element ->
                    val action = element.jsonObject
                    val id = action["id"]?.jsonPrimitive?.content ?: return@forEach
                    val previous = store.runtimeSamples().firstOrNull { it.source == endpoint.config.name && it.kind == "operator-action" && it.objectId == id }
                    val state = action["state"]?.jsonPrimitive?.content
                    val enriched = withPendingSince(action, previous, clock())
                    store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, id, "operator-action", clock(),
                        state !in setOf("FAILED", "REORGED"), enriched.toString()))
                }
                offset += actions.size
                pages++
            } while (actions.size == 100 && pages < 10)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            unavailable(endpoint, "operator-status", now)
        }
    }

    private fun unavailable(endpoint: ResolvedMonitorEndpoint, kind: String, now: Long) {
        store.recordRuntimeSample(RuntimeSample(store.deploymentId, endpoint.config.name, store.deploymentId, kind, now, false, unavailablePayload.toString()))
    }

    private fun withPendingSince(current: JsonObject, previous: RuntimeSample?, now: Long): JsonObject {
        val pending = current["pendingActions"]?.let { it is JsonArray && it.isNotEmpty() } ?: (current["state"]?.jsonPrimitive?.content in setOf("PREPARED", "SIGNED", "BROADCAST"))
        if (!pending) return current
        val old = previous?.payload?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val pendingSince = old?.get("pendingSince")?.jsonPrimitive?.longOrNull ?: now
        return JsonObject(current + ("pendingSince" to JsonPrimitive(pendingSince)))
    }

    private suspend fun getObject(endpoint: ResolvedMonitorEndpoint, path: String, authenticated: Boolean = true): JsonObject {
        val response = request(endpoint, path, authenticated)
        val body = response.bodyAsText()
        // Readiness, the one request without a token, answers 503 with its reasons; any other error status is a failure.
        if (!response.status.isSuccess() && (authenticated || body.isBlank())) error("request failed")
        return json.parseToJsonElement(body).jsonObject
    }

    private suspend fun getArray(endpoint: ResolvedMonitorEndpoint, path: String): JsonArray {
        val response = request(endpoint, path)
        if (!response.status.isSuccess()) error("request failed")
        return json.parseToJsonElement(response.bodyAsText()) as JsonArray
    }

    private suspend fun request(endpoint: ResolvedMonitorEndpoint, path: String, authenticated: Boolean = true): HttpResponse =
        client.get(endpoint.config.url.trimEnd('/') + path) {
            if (authenticated) header("Authorization", "Bearer ${endpoint.readToken}")
        }
}
