package p2pgate.rosen.operator

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexer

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
}

private class FakeChainGateway(private val blocks: Map<Int, ChainBlock>) : ErgoChainGateway {
    override suspend fun fullHeight(): Int = blocks.keys.max()
    override suspend fun headerIdAt(height: Int): String = blocks.getValue(height).id
    override suspend fun blockAt(height: Int): ChainBlock = blocks.getValue(height)
}
