package p2pgate.rosen.operator

import java.util.concurrent.ConcurrentHashMap
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainStore
import p2pgate.rosen.offchain.RosenIndexerSnapshot

enum class OperatorActionType { OPEN_DISPUTE, VOTE, FINALIZE_DISPUTE, DISSOLVE_POOL }
enum class OutboxState { PREPARED, APPROVED, SIGNED, BROADCAST, CONFIRMED, FAILED, REORGED, CANCELLED }

data class ActionRecord(
    val id: String,
    val type: OperatorActionType,
    val state: OutboxState,
    val transaction: ChainTransaction,
    val requestHash: String,
    val stateVersion: Int,
    val expiresAt: Long,
    val signedBytes: String? = null,
    val signedJson: String? = null,
    val broadcastId: String? = null,
    val error: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

data class AuditRecord(
    val sequence: Long,
    val actor: String,
    val tool: String,
    val arguments: String,
    val result: String,
    val success: Boolean,
    val recordedAt: Long,
)

enum class ControlApprovalKind { RESUME_AUTOMATION }
data class ControlApproval(
    val id: String,
    val kind: ControlApprovalKind,
    val requestHash: String,
    val stateVersion: Int,
    val expiresAt: Long,
    val executed: Boolean = false,
    val cancelled: Boolean = false,
    val createdAt: Long,
)

interface OperatorStore : ChainStore, AutoCloseable {
    fun nostrOutcome(eventId: String): String?
    fun recordNostrOutcome(eventId: String, outcome: String): Boolean
    fun isAutomationPaused(): Boolean
    fun setAutomationPaused(paused: Boolean)
    fun insertAction(action: ActionRecord)
    fun updateAction(action: ActionRecord)
    fun findAction(id: String): ActionRecord?
    fun listActions(limit: Int, offset: Int): List<ActionRecord>
    /** Actions that have no final result yet. */
    fun unsettledActions(): List<ActionRecord>
    fun conflictingActiveInputs(boxIds: Set<String>): Set<String>
    fun insertControlApproval(approval: ControlApproval)
    fun findControlApproval(id: String): ControlApproval?
    fun updateControlApproval(approval: ControlApproval)
    fun recordAudit(record: AuditRecord)
    fun recentAudit(limit: Int): List<AuditRecord>
    override fun close() {}
}

class InMemoryOperatorStore : OperatorStore {
    private val journal = mutableListOf<ChainTransaction>()
    private val snapshots = mutableMapOf<Int, RosenIndexerSnapshot>()
    private val nostr = ConcurrentHashMap<String, String>()
    private val actions = mutableMapOf<String, ActionRecord>()
    private val approvals = mutableMapOf<String, ControlApproval>()
    private val audit = mutableListOf<AuditRecord>()
    private var cursor = -1
    private var cursorHeader: String? = null
    private val blockIds = mutableMapOf<Int, String>()
    private var paused = false

    @Synchronized
    override fun cursorHeight(): Int = cursor

    @Synchronized
    override fun cursorHeaderId(): String? = cursorHeader

    @Synchronized
    override fun blockIdAt(height: Int): String? = blockIds[height]

    @Synchronized
    override fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?) {
        val height = block.height
        val transactions = block.transactions
        journal.removeAll { it.height == height }
        journal += transactions
        journal.sortBy(ChainTransaction::height)
        cursor = height
        cursorHeader = block.id
        blockIds[height] = block.id
        if (snapshot != null) snapshots[height] = snapshot
    }

    @Synchronized
    override fun latestSnapshot(): RosenIndexerSnapshot? = snapshots.toSortedMap().values.lastOrNull()

    @Synchronized
    override fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot? =
        snapshots.filterKeys { it <= height }.toSortedMap().values.lastOrNull()

    @Synchronized
    override fun journalAfter(height: Int): List<ChainTransaction> = journal.filter { it.height > height }.sortedBy(ChainTransaction::height)

    @Synchronized
    override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) {
        journal.removeAll { it.height > height }
        snapshots.keys.removeAll { it > height }
        snapshots[height] = snapshot
        blockIds.keys.removeAll { it > height }
        cursor = height
        cursorHeader = blockIds[height]
    }

    override fun nostrOutcome(eventId: String): String? = nostr[eventId]

    override fun recordNostrOutcome(eventId: String, outcome: String): Boolean = nostr.putIfAbsent(eventId, outcome) == null

    @Synchronized
    override fun isAutomationPaused(): Boolean = paused

    @Synchronized
    override fun setAutomationPaused(paused: Boolean) {
        this.paused = paused
    }

    @Synchronized
    override fun insertAction(action: ActionRecord) {
        require(actions.putIfAbsent(action.id, action) == null) { "action already exists" }
    }

    @Synchronized
    override fun updateAction(action: ActionRecord) {
        require(actions.containsKey(action.id)) { "unknown action" }
        actions[action.id] = action
    }

    @Synchronized
    override fun findAction(id: String): ActionRecord? = actions[id]

    @Synchronized
    override fun listActions(limit: Int, offset: Int): List<ActionRecord> =
        actions.values.sortedByDescending(ActionRecord::createdAt).drop(offset).take(limit)

    @Synchronized
    override fun unsettledActions(): List<ActionRecord> =
        actions.values.filter { it.state in setOf(OutboxState.PREPARED, OutboxState.APPROVED, OutboxState.SIGNED, OutboxState.BROADCAST) }
            .sortedWith(compareByDescending<ActionRecord> { it.createdAt }.thenBy { it.id })

    @Synchronized
    override fun conflictingActiveInputs(boxIds: Set<String>): Set<String> {
        val terminal = setOf(OutboxState.CONFIRMED, OutboxState.FAILED, OutboxState.REORGED, OutboxState.CANCELLED)
        val activeInputs = actions.values.filter { it.state !in terminal }
            .flatMap { action -> action.transaction.inputs.map { input -> input.id } }
        return activeInputs.toSet().intersect(boxIds)
    }

    @Synchronized
    override fun insertControlApproval(approval: ControlApproval) {
        require(approvals.putIfAbsent(approval.id, approval) == null) { "control approval already exists" }
    }

    @Synchronized
    override fun findControlApproval(id: String): ControlApproval? = approvals[id]

    @Synchronized
    override fun updateControlApproval(approval: ControlApproval) {
        require(approvals.containsKey(approval.id)) { "unknown control approval" }
        approvals[approval.id] = approval
    }

    @Synchronized
    override fun recordAudit(record: AuditRecord) {
        audit += record
    }

    @Synchronized
    override fun recentAudit(limit: Int): List<AuditRecord> = audit.takeLast(limit).reversed()
}
