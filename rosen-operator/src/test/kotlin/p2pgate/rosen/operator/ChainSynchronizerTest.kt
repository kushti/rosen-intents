package p2pgate.rosen.operator

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainStore
import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.ErgoChainGateway

class ChainSynchronizerTest {
    @Test
    fun `sync restores from journal and rolls back to common ancestor`() = runTest {
        val manifest = operatorTestManifest()
        val genesis = operatorPoolGenesis(manifest)
        val blocks = mutableMapOf(
            1 to operatorBlock(1, "block-1", "genesis-parent", listOf(genesis)),
            2 to operatorBlock(2, "block-2", "block-1", listOf(operatorEmptyTransaction(2))),
        )
        val gateway = FakeChainGateway(blocks)
        val store = InMemoryOperatorStore()
        val indexer = RosenIndexer(manifest)
        val synchronizer = ChainSynchronizer(indexer, store, gateway, startHeight = 1, snapshotIntervalBlocks = 1)
        val initial = synchronizer.syncOnce()
        assertEquals(2, initial.height)
        assertEquals("block-2", store.cursorHeaderId())
        assertNotNull(indexer.pools["01".repeat(32)])

        val restoredIndexer = RosenIndexer(manifest)
        ChainSynchronizer(restoredIndexer, store, gateway, 1, 1).restore()
        assertNotNull(restoredIndexer.pools["01".repeat(32)])

        blocks[2] = operatorBlock(2, "block-2-reorg", "block-1", listOf(operatorEmptyTransaction(2, "replacement")))
        val reorged = synchronizer.syncOnce()
        assertTrue(reorged.reorged)
        assertEquals("block-2-reorg", store.cursorHeaderId())
        assertEquals("replacement", store.journalAfter(1).single().id)
        assertNotNull(indexer.pools["01".repeat(32)])
    }

    @Test
    fun `dissolved marker survives snapshot restore and rolls back with its block`() = runTest {
        val manifest = operatorTestManifest()
        val poolId = "01".repeat(32)
        val blocks = mutableMapOf(
            1 to operatorBlock(1, "block-1", "genesis-parent", listOf(operatorPoolGenesis(manifest))),
            2 to operatorBlock(2, "block-2", "block-1", listOf(operatorEmptyTransaction(2))),
            3 to operatorBlock(3, "block-3", "block-2", listOf(operatorEmptyTransaction(3))),
        )
        val store = InMemoryOperatorStore()
        val indexer = RosenIndexer(manifest)
        val synchronizer = ChainSynchronizer(indexer, store, FakeChainGateway(blocks), 1, 1)
        synchronizer.syncOnce()
        indexer.dissolvedPools += poolId
        store.recordBlock(blocks.getValue(3), indexer.snapshot())

        val restored = RosenIndexer(manifest)
        ChainSynchronizer(restored, store, FakeChainGateway(blocks), 1, 1).restore()
        assertTrue(poolId in restored.dissolvedPools)

        blocks[3] = operatorBlock(3, "block-3-reorg", "block-2", listOf(operatorEmptyTransaction(3, "replacement")))
        assertTrue(synchronizer.syncOnce().reorged)
        assertTrue(poolId !in indexer.dissolvedPools)
        assertNotNull(indexer.pools[poolId])
    }
}

private class FakeChainGateway(private val blocks: Map<Int, ChainBlock>) : ErgoChainGateway {
    override suspend fun fullHeight(): Int = blocks.keys.max()
    override suspend fun headerIdAt(height: Int): String = blocks.getValue(height).id
    override suspend fun blockAt(height: Int): ChainBlock = blocks.getValue(height)
}
