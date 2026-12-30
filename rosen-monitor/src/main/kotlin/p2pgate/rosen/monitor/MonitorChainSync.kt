package p2pgate.rosen.monitor

import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.ErgoChainGateway

/** Synchronizes one deployment and remembers whether the last attempt failed, so that readiness can report it. */
class MonitorChainSync(
    private val store: MonitorStore,
    private val chain: ErgoChainGateway,
    private val synchronizer: ChainSynchronizer,
) {
    @Volatile
    var failed = false
        private set

    suspend fun run() {
        try {
            // Recorded before the blocks are applied, so that a synchronization that stops halfway shows as lag.
            store.recordNodeHeight(chain.fullHeight().toLong())
            store.recordNodeHeight(synchronizer.syncOnce().nodeHeight.toLong())
            failed = false
        } catch (error: Throwable) {
            failed = true
            throw error
        }
    }
}
