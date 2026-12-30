package p2pgate.rosen.monitor

import p2pgate.rosen.trace.TraceSummary

class MonitorApplication(
    private val stores: Map<String, MonitorStore>,
    private val serviceAliases: Map<String, Map<String, String>> = emptyMap(),
    private val syncs: Map<String, MonitorChainSync> = emptyMap(),
) {
    constructor(store: MonitorStore) : this(mapOf(store.deploymentId to store))

    fun overviews(): List<MonitorOverview> = stores.values.map { it.overview() }.sortedBy { it.deploymentId }
    fun store(deploymentId: String): MonitorStore = stores[deploymentId] ?: throw IllegalArgumentException("unknown_deployment")
    fun deals(deploymentId: String?, filter: MonitorDealFilter): MonitorDealPage {
        if (deploymentId != null) return store(deploymentId).listDeals(filter)
        val all = stores.values.flatMap { it.listDeals(filter.copy(cursor = 0, limit = Int.MAX_VALUE)).items }
            .sortedWith(compareByDescending<MonitoredDeal> { it.commitHeight }.thenBy { it.dealId })
        val items = all.drop(filter.cursor).take(filter.limit)
        val next = filter.cursor + items.size
        return MonitorDealPage(items, if (next < all.size) next.toString() else null)
    }

    fun deal(deploymentId: String, dealId: String): MonitorDealDetails? = store(deploymentId).dealDetails(dealId)
    fun services(deploymentId: String): List<ServiceStats> = store(deploymentId).serviceStats(serviceAliases[deploymentId] ?: emptyMap())
    fun traces(deploymentId: String, dealId: String? = null): List<TraceSummary> = store(deploymentId).traces(dealId).map { it.summary }
    fun trace(deploymentId: String, traceId: String, source: String? = null): CachedTrace? {
        val traces = store(deploymentId).traces().filter { it.summary.traceId == traceId && (source == null || it.source == source) }
        return traces.maxByOrNull { it.refreshedAt }
    }

    fun ready(): Pair<Boolean, List<String>> {
        val reasons = mutableListOf<String>()
        stores.values.forEach { store ->
            val status = runCatching { store.cursorHeight() to store.nodeHeight() }.getOrElse {
                reasons += "${store.deploymentId}:database_unavailable"
                return@forEach
            }
            if (status.first < 0) reasons += "${store.deploymentId}:chain_not_synchronized"
            if (syncs[store.deploymentId]?.failed == true) reasons += "${store.deploymentId}:chain_sync_failed"
            if (status.second - status.first > 2) reasons += "${store.deploymentId}:chain_sync_lag"
        }
        return reasons.isEmpty() to reasons
    }

    fun prometheus(now: Long = System.currentTimeMillis(), staleAfterMs: Long = 30_000): String = buildString {
        stores.values.forEach { store ->
            val deployment = store.deploymentId.prometheusLabel()
            appendLine("rosen_monitor_sync_lag{deployment=\"$deployment\"} ${(store.nodeHeight() - store.cursorHeight()).coerceAtLeast(0)}")
            appendLine("rosen_monitor_reorgs_total{deployment=\"$deployment\"} ${store.reorgCount()}")
            MonitorDealState.entries.forEach { state ->
                val count = store.allDeals().count { it.state == state }
                appendLine("rosen_monitor_deals{deployment=\"$deployment\",state=\"${state.name}\"} $count")
            }
            appendLine("rosen_monitor_disputes_open{deployment=\"$deployment\"} ${store.allDisputes().count { it.currentBoxId != null }}")
            store.allIssues().filter { it.active }.groupBy { it.severity to it.rule }.forEach { (key, issues) ->
                appendLine("rosen_monitor_issues{deployment=\"$deployment\",severity=\"${key.first}\",rule=\"${key.second.prometheusLabel()}\"} ${issues.size}")
            }
            appendLine("rosen_monitor_rejected_tracked_spends{deployment=\"$deployment\"} ${store.allEvents().count { it.type == "UNRECOGNIZED_TRACKED_SPEND" }}")
            store.runtimeSamples().groupBy { it.source }.forEach { (source, samples) ->
                val healthy = samples.all { it.healthy && now - it.observedAt <= staleAfterMs }
                appendLine("rosen_monitor_runtime_healthy{deployment=\"$deployment\",source=\"${source.prometheusLabel()}\"} ${if (healthy) 1 else 0}")
                appendLine("rosen_monitor_runtime_stale{deployment=\"$deployment\",source=\"${source.prometheusLabel()}\"} ${samples.count { now - it.observedAt > staleAfterMs }}")
            }
            appendLine("rosen_monitor_traces_incomplete{deployment=\"$deployment\"} ${store.traces().count { !it.summary.complete }}")
            appendLine("rosen_monitor_trace_errors{deployment=\"$deployment\"} ${store.traces().sumOf { it.summary.errorCount }}")
        }
    }
}

private fun String.prometheusLabel(): String = replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
