package p2pgate.rosen.offchain

import p2pgate.contracts.SigmaBridge

/** Replays dispute entries of confirmed transactions into the tracked pool trees. */
class PoolAvlRegistry(private val manifest: DeploymentManifest) : ChainAvlRegistry {
    private val provers = mutableMapOf<String, SigmaBridge.AvlInsertHelper>()

    @Synchronized
    override fun rebuild(transactions: List<ChainTransaction>) {
        provers.clear()
        transactions.forEach(::apply)
    }

    @Synchronized
    override fun apply(transaction: ChainTransaction) {
        transaction.outputs.filter(::isGenesis).forEach { provers.getOrPut(it.token(0).id) { SigmaBridge.avlEmptyInsertOnly(40, 32) } }
        val action = transaction.inputs.getOrNull(2) ?: return
        val opensDispute = action.tokens.firstOrNull() == RosenToken(manifest.openDisputeActionNft, 1) &&
            action.scriptHash == manifest.actionScripts[manifest.openDisputeActionNft]
        if (opensDispute) {
            val outputIndex = (transaction.context[2]?.get(12) ?: transaction.context[0]?.get(12))
                ?.singleOrNull()?.toInt() ?: return
            applyDispute(
                deal = transaction.inputs.getOrNull(0) ?: return,
                tracker = transaction.inputs.getOrNull(3) ?: return,
                successor = transaction.outputs.getOrNull(outputIndex) ?: return,
            )
        }
    }

    /** Anyone can send a box to the pool address, so its registers may be missing or have another type. */
    private fun isGenesis(box: RosenBox): Boolean = box.scriptHash == manifest.poolScriptHash && runCatching {
        box.tokens.size == 3 && box.token(2).amount == manifest.initialOperatorTokens && box.longs(6)[0] == 0L &&
            box.byteLists(4).all(ByteArray::isEmpty) && box.tree(5).contentEquals(manifest.emptyTree)
    }.getOrDefault(false)

    /**
     * Replays an insertion only if the tree of the spent tracker matches the tracked tree.
     * A late start or a different tree cannot update this prover.
     */
    private fun applyDispute(deal: RosenBox, tracker: RosenBox, successor: RosenBox) {
        if (tracker.scriptHash != manifest.poolScriptHash || successor.scriptHash != manifest.poolScriptHash) return
        val poolId = tracker.tokens.firstOrNull()?.id ?: return
        if (successor.tokens.firstOrNull()?.id != poolId) return
        val helper = provers[poolId] ?: return
        val (inputTree, key, value) = runCatching {
            Triple(tracker.tree(5), deal.disputeKey(), deal.originId())
        }.getOrNull() ?: return
        if (key.size != 40 || value.size != 32) return
        val trackedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
        if (!trackedTree.contentEquals(inputTree)) return
        // A repeated dispute leaves the confirmed tree and its prover unchanged.
        val updated = runCatching {
            helper.copy().takeIf { it.lookupValue(key) == null }?.also {
                it.insert(key, value)
                it.proof()
            }
        }.getOrNull() ?: return
        val outputTree = runCatching { successor.tree(5) }.getOrNull() ?: return
        val updatedTree = SigmaBridge.avlDigest(updated.tree().updateDigest(SigmaBridge.collFrom(updated.digest())))
        if (!updatedTree.contentEquals(inputTree) && updatedTree.contentEquals(outputTree)) provers[poolId] = updated
    }

    /** Prover for the next update of the confirmed tree. The tracked tree changes only through confirmed transactions. */
    @Synchronized
    fun helper(poolId: String): SigmaBridge.AvlInsertHelper = provers[poolId]?.copy() ?: error("pool AVL prover is not tracked")
}
