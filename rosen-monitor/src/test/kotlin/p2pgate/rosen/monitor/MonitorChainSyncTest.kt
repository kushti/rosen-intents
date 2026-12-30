package p2pgate.rosen.monitor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.ErgoChainGateway
import p2pgate.rosen.offchain.RosenIndexer

class MonitorChainSyncTest {
    @Test
    fun `failed synchronization is not ready until the next success`() = runTest {
        val store = InMemoryMonitorStore(testMonitorManifest(), 1)
        var nodeUp = true
        var blocksUp = false
        val chain = object : ErgoChainGateway {
            override suspend fun fullHeight(): Int = if (nodeUp) 5 else error("node is down")
            override suspend fun headerIdAt(height: Int): String = "block-$height"
            override suspend fun blockAt(height: Int): ChainBlock =
                if (blocksUp) ChainBlock("block-$height", "block-${height - 1}", height, emptyList()) else error("block is unavailable")
        }
        val sync = MonitorChainSync(store, chain, ChainSynchronizer(RosenIndexer(store.manifest), store, chain, 1, 100))
        val application = MonitorApplication(mapOf(store.deploymentId to store), syncs = mapOf(store.deploymentId to sync))
        val failed = "${store.deploymentId}:chain_sync_failed"

        assertFails { sync.run() }
        assertEquals(false to listOf(failed, "${store.deploymentId}:chain_sync_lag"), application.ready())
        assertTrue(application.prometheus().contains("rosen_monitor_sync_lag{deployment=\"${store.deploymentId}\"} 5"))

        blocksUp = true
        sync.run()
        assertEquals(true to emptyList<String>(), application.ready())

        nodeUp = false
        assertFails { sync.run() }
        assertEquals(false to listOf(failed), application.ready())
    }

    @Test
    fun `node height includes a block that arrives during the synchronization`() = runTest {
        val store = InMemoryMonitorStore(testMonitorManifest(), 1)
        var nodeHeight = 5
        val chain = object : ErgoChainGateway {
            override suspend fun fullHeight(): Int = nodeHeight++
            override suspend fun headerIdAt(height: Int): String = "block-$height"
            override suspend fun blockAt(height: Int): ChainBlock = ChainBlock("block-$height", "block-${height - 1}", height, emptyList())
        }
        MonitorChainSync(store, chain, ChainSynchronizer(RosenIndexer(store.manifest), store, chain, 1, 100)).run()
        val overview = store.overview()
        assertEquals(6L to 6L, overview.chainHeight to overview.nodeHeight)
    }
}
