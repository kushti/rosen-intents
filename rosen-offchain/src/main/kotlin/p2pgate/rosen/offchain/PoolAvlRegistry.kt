package p2pgate.rosen.offchain

import java.nio.ByteBuffer
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

class PoolAvlRegistry(private val manifest: DeploymentManifest) : ChainAvlRegistry {
    private val provers = mutableMapOf<String, SigmaBridge.AvlInsertHelper>()

    override fun rebuild(transactions: List<ChainTransaction>) {
        provers.clear()
        transactions.forEach(::apply)
    }

    override fun apply(transaction: ChainTransaction) {
        transaction.outputs.forEach { output ->
            if (output.scriptHash == manifest.poolScriptHash && output.tokens.size == 3 && output.token(2).amount == manifest.initialOperatorTokens &&
                output.longs(6)[0] == 0L && output.byteLists(4).all(ByteArray::isEmpty)
            ) {
                val helper = SigmaBridge.avlEmptyInsertOnly(40, 32)
                require(SigmaBridge.avlDigest(helper.tree()).contentEquals(output.tree(5))) { "unexpected pool AVL genesis" }
                provers[output.token(0).id] = helper
            }
        }
        val openAction = transaction.inputs.getOrNull(2)?.tokens?.firstOrNull()?.id == manifest.openDisputeActionNft
        if (!openAction) return
        val tracker = transaction.inputs.getOrNull(3) ?: return
        val poolId = tracker.token(0).id
        val helper = provers[poolId] ?: error("pool AVL prover is not tracked")
        val deal = transaction.inputs[0]
        val key = deal.byteLists(6)[0] + ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
        val origin = deal.originId()
        val treeMode = transaction.context[0]?.get(4)?.firstOrNull()?.toInt() ?: error("missing AVL tree mode")
        val existing = helper.lookupValue(key)
        when (treeMode) {
            0 -> {
                if (existing == null) helper.insert(key, origin) else require(existing.contentEquals(origin)) { "pool AVL dispute origin conflict" }
            }
            1 -> {
                require(existing?.contentEquals(origin) == true) { "pool AVL dispute origin mismatch" }
                helper.lookup(key)
            }
            else -> error("invalid AVL tree mode")
        }
        val output = transaction.outputs.firstOrNull { it.tokens.firstOrNull()?.id == poolId && it.scriptHash == manifest.poolScriptHash }
            ?: error("missing pool tracker output")
        require(SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest()))).contentEquals(output.tree(5))) {
            "pool AVL transition does not match confirmed output"
        }
    }

    fun helper(poolId: String): SigmaBridge.AvlInsertHelper = provers[poolId] ?: error("pool AVL prover is not tracked")
}
