package p2pgate.rosen.operator

import java.util.concurrent.ConcurrentHashMap
import p2pgate.rosen.evidence.ConnectorHealth
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EvidenceWatchStore
import p2pgate.rosen.offchain.*
import p2pgate.rosen.trace.TraceFlow
import p2pgate.rosen.trace.TraceStore
import p2pgate.rosen.trace.toResponse
import kotlinx.serialization.Serializable

@Serializable
data class ReadyResponse(val ready: Boolean, val automationReady: Boolean, val reasons: List<String>)
@Serializable
data class OperatorStatusResponse(
    val deploymentId: String,
    val poolId: String,
    val operatorIndex: Int,
    val roles: Set<OperatorRole>,
    val chainHeight: Int,
    val nodeHeight: Int,
    val syncLag: Int,
    val ergoNodeUp: Boolean,
    val databaseUp: Boolean,
    val relaysUp: Int,
    val relaysRequired: Int,
    val connectorHealth: Map<String, Map<String, Boolean>>,
    val automationPaused: Boolean,
    val readOnly: Boolean,
    val watchCounts: Map<String, Int>,
    val actionCounts: Map<String, Int>,
    val poolDissolved: Boolean = false,
)
@Serializable
data class PoolStateResponse(
    val poolId: String,
    val formed: Boolean,
    val formedCount: Long,
    val disputeTokens: Long,
    val permits: Int,
    val dissolved: Boolean = false,
)
@Serializable
data class DealStateResponse(val dealId: String, val status: Long, val serviceDeadline: Long, val flags: Long, val dispute: String?)
@Serializable
data class QuorumResponse(val dealId: String, val reportKind: Int?, val stamps: Int, val required: Int, val evidenceCurrent: Boolean)
@Serializable
data class WatchResponse(val chainId: String, val dealId: String, val reportKind: Int, val status: String, val inclusionHeight: Long?, val minConfirmations: Int)
@Serializable
data class ActionResponse(
    val id: String,
    val type: String,
    val state: String,
    val requestHash: String,
    val stateVersion: Int,
    val expiresAt: Long,
    val broadcastId: String?,
    val error: String?,
    val createdAt: Long,
    val updatedAt: Long,
)
@Serializable
data class ErrorResponse(val tool: String, val result: String, val recordedAt: Long)

class OperatorRuntimeState(
    val deploymentId: String,
    val poolId: String,
    val operatorIndex: Int,
    val roles: Set<OperatorRole>,
    val readOnly: Boolean,
    val relaysRequired: Int,
) {
    @Volatile var chainHeight = -1
    @Volatile var nodeHeight = -1
    @Volatile var ergoNodeUp = false
    @Volatile var databaseUp = false
    @Volatile var relaysUp = 0
    @Volatile var poolDissolved = false
    @Volatile var connectorHealth: Map<String, ConnectorHealth> = emptyMap()
    private val quorums = ConcurrentHashMap<String, QuorumResponse>()

    fun updateQuorum(quorum: QuorumResponse) {
        quorums[quorum.dealId + ":" + quorum.reportKind] = quorum
    }

    fun quorum(dealId: String, reportKind: Int?): QuorumResponse =
        quorums[dealId + ":" + reportKind] ?: QuorumResponse(dealId, reportKind, 0, 5, evidenceCurrent = false)
}

class OperatorQueryService(
    private val indexer: RosenIndexer,
    private val store: OperatorStore,
    private val runtime: OperatorRuntimeState,
    private val watches: EvidenceWatchStore?,
    private val traces: TraceStore?,
) {
    fun ready(): ReadyResponse {
        val reasons = mutableListOf<String>()
        val database = runCatching { store.cursorHeight(); true }.getOrDefault(false)
        runtime.databaseUp = database
        if (!database) reasons += "database_unavailable"
        if (!runtime.ergoNodeUp) reasons += "ergo_node_unavailable"
        if (runtime.relaysUp < runtime.relaysRequired) reasons += "nostr_relays_unavailable"
        if (runtime.roles.any { it != OperatorRole.ATTESTATION }) {
            if (runtime.connectorHealth.isEmpty()) reasons += "evidence_connectors_unavailable"
            runtime.connectorHealth.forEach { (chain, health) ->
                health.components.forEach { (component, up) -> if (!up) reasons += "${chain}_${component}_unavailable" }
            }
        }
        if (runtime.nodeHeight >= 0 && runtime.nodeHeight - runtime.chainHeight > 2) reasons += "chain_sync_lag"
        val automationReady = reasons.isEmpty() && !store.isAutomationPaused() && !runtime.readOnly && !runtime.poolDissolved
        return ReadyResponse(reasons.isEmpty(), automationReady, reasons)
    }

    fun status(): OperatorStatusResponse {
        val watchCounts = watches?.byStatus(null, *EvidenceWatchStatus.entries.toTypedArray())?.groupingBy { it.status.name }?.eachCount() ?: emptyMap()
        val actionCounts = store.listActions(1000, 0).groupingBy { it.state.name }.eachCount()
        return OperatorStatusResponse(
            runtime.deploymentId, runtime.poolId, runtime.operatorIndex, runtime.roles,
            runtime.chainHeight, runtime.nodeHeight, (runtime.nodeHeight - runtime.chainHeight).coerceAtLeast(0),
            runtime.ergoNodeUp, runtime.databaseUp, runtime.relaysUp, runtime.relaysRequired,
            runtime.connectorHealth.mapValues { it.value.components }, store.isAutomationPaused(), runtime.readOnly,
            watchCounts, actionCounts, runtime.poolDissolved,
        )
    }

    fun poolState(): PoolStateResponse {
        if (runtime.poolDissolved || runtime.poolId in indexer.dissolvedPools) {
            return PoolStateResponse(runtime.poolId, formed = false, formedCount = 0, disputeTokens = 0, permits = 0, dissolved = true)
        }
        val pool = indexer.pools.getValue(runtime.poolId)
        return PoolStateResponse(runtime.poolId, pool.formed, pool.box.longs(6)[0], pool.box.token(1).amount, pool.permits.size)
    }

    fun dealState(dealId: String): DealStateResponse? {
        val deal = indexer.trackedDeal(dealId)?.box ?: return null
        val dispute = indexer.disputes.values.firstOrNull { it.box.byteLists(7)[1].toHex() == dealId }
        return DealStateResponse(dealId, deal.longs(7)[3], deal.longs(7)[4], deal.longs(7)[6], dispute?.box?.longs(6)?.let { "result=${it[3]},kind=${it[2]},deadline=${it[1]}" })
    }

    fun quorum(dealId: String, reportKind: Int?): QuorumResponse {
        require(dealId.length == 64) { "dealId must be 32-byte hex" }
        require(reportKind == null || reportKind == 0 || reportKind == 1) { "invalid reportKind" }
        return runtime.quorum(dealId, reportKind)
    }

    fun watches(limit: Int, offset: Int): List<WatchResponse> =
        watches?.byStatus(null, *EvidenceWatchStatus.entries.toTypedArray())?.sortedBy { it.dealId }?.drop(offset)?.take(limit)?.map {
            WatchResponse(it.chainId, it.dealId, it.reportKind, it.status.name, it.inclusionHeight, it.minConfirmations)
        } ?: emptyList()

    fun actions(limit: Int, offset: Int): List<ActionResponse> = store.listActions(limit, offset).map(::actionResponse)
    fun action(id: String): ActionResponse? = store.findAction(id)?.let(::actionResponse)

    fun trace(traceId: String) = traces?.load(traceId)?.redacted()?.toResponse()

    fun recentErrors(limit: Int): List<ErrorResponse> = store.recentAudit(limit).filter { !it.success }.map {
        ErrorResponse(it.tool, redactText(it.result), it.recordedAt)
    }

    private fun actionResponse(action: ActionRecord) = ActionResponse(
        action.id, action.type.name, action.state.name, action.requestHash, action.stateVersion,
        action.expiresAt, action.broadcastId, action.error?.let(::redactText), action.createdAt, action.updatedAt,
    )
}

fun redactText(text: String): String = text
    .replace(Regex("\\b[0-9a-fA-F]{64}\\b"), "<redacted>")
    .replace(Regex("\\b[1-9A-HJ-NP-Za-km-z]{90,110}\\b"), "<redacted>")

private fun TraceFlow.redacted() = copy(messages = messages.map { (message, observations) ->
    message.copy(payload = null) to observations.map { it.copy(error = it.error?.let(::redactText)) }
}.toMap())
