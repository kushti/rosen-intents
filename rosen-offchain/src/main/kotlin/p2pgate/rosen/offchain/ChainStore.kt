package p2pgate.rosen.offchain

interface ChainStore {
    fun cursorHeight(): Int
    fun cursorHeaderId(): String?
    fun blockIdAt(height: Int): String?
    fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?)
    fun latestSnapshot(): RosenIndexerSnapshot?
    fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot?
    fun journalAfter(height: Int): List<ChainTransaction>
    fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot)
}
