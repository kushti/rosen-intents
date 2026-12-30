package p2pgate.rosen.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.toHex

class ServiceDaemon(
    private val config: ServiceConfig,
    private val store: ServiceStore,
    private val indexer: RosenIndexer,
    private val synchronizer: ChainSynchronizer,
    private val runtime: ServiceRuntimeState,
    private val nostr: ServiceNostrWorker,
    private val orchestrator: ServiceOrchestrator,
    private val planner: ServiceActionPlanner,
    private val quotePolicy: StaticQuotePolicy,
) {
    private val jobs = mutableListOf<Job>()

    suspend fun initialize() {
        syncOnce()
        runtime.requiredOperatorCatalogs = (config.vaultIds.mapNotNull { indexer.vaults[it]?.box?.bytes(9)?.toHex() } +
            listOf(config.sourcePoolId, config.destinationPoolId)).distinct().size * 8
        runtime.connectorHealth = orchestrator.evidenceHealth()
        planner.recover()
        config.vaultIds.forEach { vaultId ->
            nostr.publishVaultCatalog(vaultId, quotePolicy.pairs.flatMap { listOf(it.sourceChain, it.destinationChain) }.distinct(),
                quotePolicy.pairs.flatMap { listOf(it.sourceAsset, it.destinationAsset) }.distinct())
        }
    }

    fun start(scope: CoroutineScope) {
        nostr.start(scope)
        jobs += scope.launch {
            while (isActive) {
                runCatching { syncOnce() }.onFailure { runtime.databaseUp = runCatching { store.cursorHeight(); true }.getOrDefault(false) }
                delay(config.syncPollMs)
            }
        }
        jobs += scope.launch {
            while (isActive) {
                workOnce()
                delay(config.workPollMs)
            }
        }
    }

    suspend fun workOnce() {
        runStep { runtime.connectorHealth = orchestrator.evidenceHealth() }
        runStep { orchestrator.refreshEvidence() }
        runStep { planner.recover() }
        runStep { planner.work() }
    }

    suspend fun syncOnce() {
        val status = synchronizer.syncOnce()
        runtime.chainHeight = status.height
        runtime.nodeHeight = status.nodeHeight
        runtime.databaseUp = true
        if (status.reorged) planner.recover()
    }

    private suspend inline fun runStep(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
        }
    }
}
