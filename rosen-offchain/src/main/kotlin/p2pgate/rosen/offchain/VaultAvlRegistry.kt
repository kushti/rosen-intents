package p2pgate.rosen.offchain

import p2pgate.contracts.SigmaBridge

/** Replays and applies protocol AVL state transitions during chain synchronization. */
interface ChainAvlRegistry {
    fun rebuild(transactions: List<ChainTransaction>)
    fun apply(transaction: ChainTransaction)
}

/** Delegates AVL replay and updates to an ordered collection of registries. */
class CompositeAvlRegistry(private val registries: List<ChainAvlRegistry>) : ChainAvlRegistry {
    constructor(vararg registries: ChainAvlRegistry) : this(registries.toList())
    override fun rebuild(transactions: List<ChainTransaction>) = registries.forEach { it.rebuild(transactions) }
    override fun apply(transaction: ChainTransaction) = registries.forEach { it.apply(transaction) }
}

data class VaultAvlUpdate(val digest: ByteArray, val proof: ByteArray)

/** Maintains vault nonce AVL provers and prepares verified Commit updates. */
class VaultAvlRegistry(private val manifest: DeploymentManifest) : ChainAvlRegistry {
    private val provers = mutableMapOf<String, SigmaBridge.AvlInsertHelper>()

    @Synchronized
    override fun rebuild(transactions: List<ChainTransaction>) {
        provers.clear()
        transactions.forEach(::apply)
    }

    @Synchronized
    override fun apply(transaction: ChainTransaction) {
        transaction.outputs.filter(::isGenesis).forEach { provers.getOrPut(it.token(0).id) { SigmaBridge.avlEmptyInsertOnly() } }
        transaction.inputs.forEachIndexed { index, input ->
            val variables = transaction.context[index].orEmpty()
            val selector = variables[0]?.singleOrNull()?.toInt()?.and(0xff) ?: return@forEachIndexed
            if (input.scriptHash == manifest.vaultScriptHash && selector / 10 == 0) {
                applyCommit(input, variables[1] ?: return@forEachIndexed, transaction.outputs.getOrNull(selector % 10))
            }
        }
    }

    /** Anyone can send a box to the vault address, so its tokens and registers may be missing or have another type. */
    private fun isGenesis(box: RosenBox): Boolean = box.scriptHash == manifest.vaultScriptHash && runCatching {
        box.tokens.isNotEmpty() && box.long(6) == -1L && box.tree(5).contentEquals(manifest.vaultEmptyTree)
    }.getOrDefault(false)

    /**
     * Replays an insertion only if the tree of the spent vault matches the tracked tree.
     * Missing context, tokens, or registers are not a tracked update.
     */
    private fun applyCommit(vault: RosenBox, encodedTerms: ByteArray, successor: RosenBox?) {
        val vaultId = vault.tokens.firstOrNull()?.id ?: return
        val helper = provers[vaultId] ?: return
        val (tree, nonce) = runCatching { vault.tree(5) to vault.long(6) }.getOrNull() ?: return
        if (!currentDigest(helper).contentEquals(tree)) return
        if (successor?.scriptHash != manifest.vaultScriptHash || successor.tokens.firstOrNull()?.id != vaultId) return
        val updated = runCatching {
            helper.copy().also {
                it.insert(nonceKey(nonce + 1), RosenProtocol.dealId(encodedTerms))
                it.proof()
            }
        }.getOrNull() ?: return
        val (confirmedTree, confirmedNonce) = runCatching { successor.tree(5) to successor.long(6) }.getOrNull() ?: return
        if (confirmedNonce == nonce + 1 && currentDigest(updated).contentEquals(confirmedTree)) provers[vaultId] = updated
    }

    fun prepareCommit(vault: RosenBox, terms: RosenDealTerms): VaultAvlUpdate {
        require(vault.scriptHash == manifest.vaultScriptHash && terms.vaultId.contentEquals(vault.token(0).id.hexToBytes()))
        require(terms.nonce == vault.long(6) + 1) { "vault nonce is not current" }
        val helper = helper(terms.vaultId.toHex())
        val key = nonceKey(terms.nonce)
        require(helper.lookupValue(key) == null) { "vault nonce is already present in the AVL tree" }
        helper.insert(key, terms.dealId)
        val proof = helper.proof()
        val digest = currentDigest(helper)
        val verifier = SigmaBridge.avlVerifier(vault.tree(5), proof, 8, -1)
        require(SigmaBridge.avlInsert(verifier, key, terms.dealId)) { "vault AVL proof does not match on-chain tree" }
        require(SigmaBridge.avlVerifierDigest(verifier).contentEquals(digest)) { "vault AVL digest mismatch" }
        return VaultAvlUpdate(digest, proof)
    }

    /** Prover for the next update of the confirmed tree. The tracked tree changes only through confirmed transactions. */
    @Synchronized
    fun helper(vaultId: String): SigmaBridge.AvlInsertHelper = provers[vaultId]?.copy() ?: error("vault AVL prover is not tracked")

    private fun currentDigest(helper: SigmaBridge.AvlInsertHelper): ByteArray =
        SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))

    private fun nonceKey(nonce: Long): ByteArray = longBytes(nonce + 1)
}
