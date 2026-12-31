package p2pgate.rosen.operator

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import p2pgate.monero.verifier.*
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EvidenceWatchStore
import p2pgate.rosen.offchain.*

class OperatorDaemon(
    private val config: OperatorConfig,
    private val indexer: RosenIndexer,
    private val store: OperatorStore,
    private val runtime: OperatorRuntimeState,
    private val synchronizer: ChainSynchronizer,
    private val node: RosenErgoNode,
    private val nostr: OperatorNostrWorker,
    private val watches: EvidenceWatchStore?,
    private val pipeline: EvidenceCoordinator?,
    private val transactions: ControlTransactionFactory,
    private val outbox: ActionOutbox,
    private val executor: TransactionExecutor,
    private val operatorPublicKey: ByteArray,
) {
    private val unresolvedSignedIds = ConcurrentHashMap.newKeySet<String>()
    private var startupActionsCaptured = false

    fun start(scope: CoroutineScope) {
        captureStartupActions()
        scope.launch { chainLoop() }
        scope.launch { evidenceLoop() }
        nostr.start(scope)
    }

    suspend fun initialize() {
        synchronizer.restore()
        val status = synchronizer.syncOnce()
        runtime.chainHeight = status.height
        runtime.nodeHeight = status.nodeHeight
        runtime.ergoNodeUp = true
        val pool = indexer.pools[config.poolId]
        if (pool == null) {
            require(config.poolId in indexer.dissolvedPools) { "configured pool is not tracked at chain start height" }
            runtime.poolDissolved = true
            recoverStartupActions(status.reorged)
            return
        }
        require(pool.formed) { "configured pool is not formed" }
        val secretKey = pool.box.byteLists(4)[config.operatorIndex]
        require(secretKey.contentEquals(operatorPublicKey)) { "operator key does not match registered pool slot" }
        runtime.poolDissolved = false
        recoverStartupActions(status.reorged)
    }

    private suspend fun chainLoop() {
        while (true) {
            try {
                val status = synchronizer.syncOnce()
                runtime.chainHeight = status.height
                runtime.nodeHeight = status.nodeHeight
                runtime.ergoNodeUp = true
                runtime.poolDissolved = config.poolId in indexer.dissolvedPools
                reconcileOutbox(status.reorged)
                if (!store.isAutomationPaused() && !config.readOnly && !runtime.poolDissolved) automateDisputes()
            } catch (error: Throwable) {
                runtime.ergoNodeUp = false
                workerError("chain", error)
            }
            delay(config.syncPollMs)
        }
    }

    private suspend fun evidenceLoop() {
        while (true) {
            try {
                pipeline?.checkReorgs()
                runtime.connectorHealth = pipeline?.health() ?: emptyMap()
            } catch (error: Throwable) {
                runtime.connectorHealth = emptyMap()
                workerError("evidence", error)
            }
            delay(config.evidencePollMs)
        }
    }

    private suspend fun recoverStartupActions(reorged: Boolean) {
        captureStartupActions()
        reconcileOutbox(reorged)
    }

    @Synchronized
    private fun captureStartupActions() {
        if (startupActionsCaptured) return
        store.unsettledActions().forEach { action ->
            if (action.state == OutboxState.SIGNED) unresolvedSignedIds += action.id
            // One process owns the database, so this action stopped before it was stored as signed and submitted.
            else if (action.state == OutboxState.APPROVED) outbox.cancel(action.id, action.requestHash)
        }
        startupActionsCaptured = true
    }

    private suspend fun reconcileOutbox(reorged: Boolean) {
        outbox.cancelExpired()
        val unsettled = store.unsettledActions()
        if (unresolvedSignedIds.isNotEmpty()) {
            val stillSigned = unsettled.asSequence().filter { it.state == OutboxState.SIGNED }.map { it.id }.toSet()
            unresolvedSignedIds.retainAll(stillSigned)
        }
        unsettled.forEach { action ->
            if (action.state == OutboxState.BROADCAST) reconcileBroadcast(action, reorged)
            else if (action.id in unresolvedSignedIds) reconcileStartupSigned(action)
        }
    }

    private suspend fun reconcileBroadcast(action: ActionRecord, reorged: Boolean) {
        val id = action.broadcastId ?: return
        // The outputs have at least the height stateVersion, so no earlier block can contain the transaction.
        val confirmed = store.journalAfter(action.stateVersion - 1).any { it.id == id }
        if (confirmed) outbox.markConfirmed(action.id)
        else if (mempoolStatus(id) == MempoolStatus.LOST) {
            if (reorged) outbox.markReorged(action.id)
            else outbox.markFailed(action.id, "transaction is neither in a block nor in the mempool")
        }
    }

    private suspend fun reconcileStartupSigned(action: ActionRecord) {
        val id = action.broadcastId?.takeIf { it.isNotBlank() } ?: return
        // The outputs have at least the height stateVersion, so no earlier block can contain the transaction.
        if (store.journalAfter(action.stateVersion - 1).any { it.id == id }) {
            outbox.markConfirmed(action.id)
            unresolvedSignedIds.remove(action.id)
            return
        }
        when (mempoolStatus(id)) {
            MempoolStatus.PRESENT -> {
                outbox.markBroadcast(action.id, id)
                unresolvedSignedIds.remove(action.id)
            }
            MempoolStatus.LOST -> {
                outbox.markFailed(action.id, "signed transaction is neither in a block nor in the mempool")
                unresolvedSignedIds.remove(action.id)
            }
            MempoolStatus.UNKNOWN -> Unit
        }
    }

    private enum class MempoolStatus { PRESENT, LOST, UNKNOWN }

    /** A transaction also leaves the mempool with its block. The last block is read after that, to wait until it is synchronized. */
    private suspend fun mempoolStatus(transactionId: String): MempoolStatus = try {
        if (node.unconfirmedTransactionById(transactionId) != null) MempoolStatus.PRESENT
        else {
            val cursor = store.cursorHeaderId()
            if (cursor != null && node.bestFullHeaderId() == cursor) MempoolStatus.LOST
            else MempoolStatus.UNKNOWN
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        MempoolStatus.UNKNOWN
    }

    private suspend fun automateDisputes() {
        automateVotes()
        automateFinalization()
    }

    private suspend fun automateVotes() {
        val signed = watches?.byStatus(null, EvidenceWatchStatus.SIGNED).orEmpty()
        signed.forEach { watch ->
            val dispute = indexer.disputes.values.firstOrNull {
                it.box.byteLists(7)[1].toHex() == watch.dealId && it.box.longs(6)[2] == watch.reportKind.toLong() && it.box.longs(6)[3] == 0L
            }?.box ?: return@forEach
            if (dispute.byteLists(7)[0].toHex() != config.poolId || runtime.chainHeight >= dispute.longs(6)[1]) return@forEach
            if (dispute.byteLists(8)[config.operatorIndex].isNotEmpty()) return@forEach
            val digest = watch.eventDigest?.hexToBytes() ?: return@forEach
            executeAutomatic(OperatorActionType.VOTE, "auto:vote:${dispute.id}:${digest.toHex()}") {
                transactions.vote(watch.dealId, watch.reportKind, digest, runtime.chainHeight)
            }
        }
    }

    private suspend fun automateFinalization() {
        indexer.disputes.values.map { it.box }.filter {
            it.byteLists(7)[0].toHex() == config.poolId && it.longs(6)[3] == 0L
        }.forEach { dispute ->
            val winning = dispute.byteLists(8).filter { it.isNotEmpty() }.firstOrNull { candidate ->
                dispute.byteLists(8).count { it.contentEquals(candidate) } >= 5
            }
            val expired = runtime.chainHeight >= dispute.longs(6)[1]
            if (winning == null && !expired) return@forEach
            val dealId = dispute.byteLists(7)[1].toHex()
            executeAutomatic(OperatorActionType.FINALIZE_DISPUTE, "auto:finalize:${dispute.id}:${winning?.toHex()}") {
                transactions.finalizeDispute(dealId, dispute.longs(6)[2].toInt(), winning, runtime.chainHeight)
            }
        }
    }

    /** Tries an action at most once per block and waits while another action uses one of its boxes. */
    private suspend fun executeAutomatic(type: OperatorActionType, key: String, build: suspend () -> ChainTransaction) {
        val blockKey = "$key:${runtime.chainHeight}"
        if (outbox.find(type, blockKey) != null) return
        val transaction = build()
        if (store.conflictingActiveInputs(transaction.inputs.map { it.id }.toSet()).isNotEmpty()) return
        val action = outbox.prepare(type, transaction, runtime.chainHeight, blockKey)
        executor.execute(outbox.approve(action.id, action.requestHash, runtime.chainHeight))
    }

    private fun workerError(worker: String, error: Throwable) {
        store.recordAudit(AuditRecord(0, "worker", worker, "", redactText(error.message ?: error::class.simpleName.orEmpty()), false, System.currentTimeMillis() / 1000))
    }
}
