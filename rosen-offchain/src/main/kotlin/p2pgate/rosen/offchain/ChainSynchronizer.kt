package p2pgate.rosen.offchain

import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenIndexerSnapshot

data class ChainBlock(
    val id: String,
    val parentId: String,
    val height: Int,
    val transactions: List<ChainTransaction>,
)

data class ChainSyncStatus(
    val height: Int,
    val nodeHeight: Int,
    val reorged: Boolean,
    val appliedBlocks: Int,
)

/** Minimal chain reader required by the synchronizer. */
interface ErgoChainGateway {
    suspend fun fullHeight(): Int
    suspend fun headerIdAt(height: Int): String
    suspend fun blockAt(height: Int): ChainBlock
}

/** Restores indexed and AVL state, applies confirmed blocks, and rolls back reorgs to a common ancestor. */
class ChainSynchronizer(
    private val indexer: RosenIndexer,
    private val store: ChainStore,
    private val chain: ErgoChainGateway,
    private val startHeight: Int,
    private val snapshotIntervalBlocks: Int,
    private val avlRegistry: ChainAvlRegistry = PoolAvlRegistry(indexer.manifest),
) {
    private var avlInitialized = false

    suspend fun restore() {
        if (!avlInitialized) {
            avlRegistry.rebuild(store.journalAfter(startHeight - 1))
            avlInitialized = true
        }
        val snapshot = store.latestSnapshot()
        if (snapshot == null) {
            indexer.restore(emptySnapshot(startHeight - 1))
        } else {
            indexer.restore(snapshot)
        }
        store.journalAfter(snapshot?.lastHeight ?: (startHeight - 1)).forEach(::applyTransaction)
    }

    suspend fun syncOnce(): ChainSyncStatus {
        restore()
        val nodeHeight = chain.fullHeight()
        var height = store.cursorHeight().coerceAtLeast(startHeight - 1)
        var reorged = false
        if (height >= startHeight && store.cursorHeaderId() != chain.headerIdAt(height)) {
            val ancestor = findCommonAncestor(height)
            rollback(ancestor)
            height = ancestor
            reorged = true
        }
        var applied = 0
        while (height < nodeHeight) {
            val next = height + 1
            val block = chain.blockAt(next)
            require(block.height == next) { "node returned wrong block height" }
            if (height >= startHeight) require(block.parentId == store.cursorHeaderId()) { "block does not extend tracked chain" }
            block.transactions.forEach { applyTransaction(it, updateAvl = true) }
            val snapshot = if (next % snapshotIntervalBlocks == 0) indexer.snapshot() else null
            store.recordBlock(block, snapshot)
            height = next
            applied++
        }
        return ChainSyncStatus(height, nodeHeight, reorged, applied)
    }

    private suspend fun findCommonAncestor(fromHeight: Int): Int {
        for (height in fromHeight downTo startHeight) {
            val tracked = store.blockIdAt(height) ?: continue
            if (tracked == chain.headerIdAt(height)) return height
        }
        return startHeight - 1
    }

    private fun rollback(height: Int) {
        val snapshot = store.snapshotAtOrBefore(height) ?: emptySnapshot(startHeight - 1)
        indexer.restore(snapshot)
        store.journalAfter(snapshot.lastHeight).filter { it.height <= height }.forEach(::applyTransaction)
        avlRegistry.rebuild(store.journalAfter(startHeight - 1).filter { it.height <= height })
        avlInitialized = true
        store.rollbackTo(height, indexer.snapshot())
    }

    private fun applyTransaction(transaction: ChainTransaction, updateAvl: Boolean = false) {
        try {
            transaction.outputs.forEach { output ->
                val token = output.tokens.firstOrNull() ?: return@forEach
                if (token.amount == 1L && indexer.manifest.actionScripts[token.id] == output.scriptHash) {
                    indexer.registerActionGenesis(output, token.id)
                }
            }
            indexer.apply(transaction)
            if (updateAvl) avlRegistry.apply(transaction)
        } catch (error: Throwable) {
            avlInitialized = false
            throw error
        }
    }

    private fun emptySnapshot(height: Int) = RosenIndexerSnapshot(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), height)
}
