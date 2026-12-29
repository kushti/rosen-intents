package p2pgate.rosen.operator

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
    fun start(scope: CoroutineScope) {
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
            return
        }
        require(pool.formed) { "configured pool is not formed" }
        val secretKey = pool.box.byteLists(4)[config.operatorIndex]
        require(secretKey.contentEquals(operatorPublicKey)) { "operator key does not match registered pool slot" }
    }

    private suspend fun chainLoop() {
        while (true) {
            try {
                val status = synchronizer.syncOnce()
                runtime.chainHeight = status.height
                runtime.nodeHeight = status.nodeHeight
                runtime.ergoNodeUp = true
                runtime.poolDissolved = config.poolId in indexer.dissolvedPools
                reconcileBroadcasts(status.reorged)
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

    private suspend fun reconcileBroadcasts(reorged: Boolean) {
        store.listActions(1000, 0).filter { it.state == OutboxState.BROADCAST }.forEach { action ->
            val id = action.broadcastId ?: return@forEach
            val confirmed = runCatching { node.transactionById(id) != null }.getOrDefault(false)
            if (confirmed) outbox.markConfirmed(action.id)
            else if (reorged) outbox.markReorged(action.id)
        }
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
            val transaction = transactions.vote(watch.dealId, watch.reportKind, digest, runtime.chainHeight)
            executeAutomatic(OperatorActionType.VOTE, transaction, "auto:vote:${dispute.id}:${digest.toHex()}")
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
            val transaction = transactions.finalizeDispute(dealId, dispute.longs(6)[2].toInt(), winning, runtime.chainHeight)
            executeAutomatic(OperatorActionType.FINALIZE_DISPUTE, transaction, "auto:finalize:${dispute.id}:${winning?.toHex()}")
        }
    }

    private suspend fun executeAutomatic(type: OperatorActionType, transaction: ChainTransaction, key: String) {
        val action = outbox.prepare(type, transaction, runtime.chainHeight, key)
        if (action.state == OutboxState.PREPARED) outbox.approve(action.id, action.requestHash, runtime.chainHeight)
        val current = store.findAction(action.id) ?: action
        if (current.state == OutboxState.APPROVED) executor.execute(current)
    }

    private fun workerError(worker: String, error: Throwable) {
        store.recordAudit(AuditRecord(0, "worker", worker, "", redactText(error.message ?: error::class.simpleName.orEmpty()), false, System.currentTimeMillis() / 1000))
    }
}
