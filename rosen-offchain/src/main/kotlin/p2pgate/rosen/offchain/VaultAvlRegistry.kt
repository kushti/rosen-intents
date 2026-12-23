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

    override fun rebuild(transactions: List<ChainTransaction>) {
        provers.clear()
        transactions.forEach(::apply)
    }

    override fun apply(transaction: ChainTransaction) {
        transaction.outputs.forEach { output ->
            if (output.scriptHash == manifest.vaultScriptHash && output.long(6) == -1L) {
                val helper = SigmaBridge.avlEmptyInsertOnly()
                require(SigmaBridge.avlDigest(helper.tree()).contentEquals(output.tree(5))) { "unexpected vault AVL genesis" }
                provers[output.token(0).id] = helper
            }
        }
        val vault = transaction.inputs.firstOrNull { it.scriptHash == manifest.vaultScriptHash } ?: return
        val selector = transaction.context[0]?.get(0)?.firstOrNull()?.toInt()?.and(0xff) ?: return
        if (selector / 10 != 0) return
        val encodedTerms = transaction.context[0]?.get(1) ?: return
        val terms = RosenDealTerms.decode(encodedTerms, manifest.disputeMinNanoErg, manifest.minimumPayoutAmount)
        if (!terms.vaultId.contentEquals(vault.token(0).id.hexToBytes()) || terms.nonce != vault.long(6) + 1) return
        val helper = provers[terms.vaultId.toHex()] ?: error("vault AVL prover is not tracked")
        val key = nonceKey(terms.nonce)
        val existing = helper.lookupValue(key)
        if (existing == null) helper.insert(key, terms.dealId) else require(existing.contentEquals(terms.dealId)) { "vault AVL nonce conflict" }
        val output = transaction.outputs.firstOrNull {
            it.scriptHash == manifest.vaultScriptHash && it.tokens.firstOrNull()?.id == terms.vaultId.toHex()
        } ?: error("missing vault output")
        require(currentDigest(helper).contentEquals(output.tree(5))) { "vault AVL transition does not match confirmed output" }
    }

    fun prepareCommit(vault: RosenBox, terms: RosenDealTerms): VaultAvlUpdate {
        require(vault.scriptHash == manifest.vaultScriptHash && terms.vaultId.contentEquals(vault.token(0).id.hexToBytes()))
        require(terms.nonce == vault.long(6) + 1) { "vault nonce is not current" }
        val helper = provers[terms.vaultId.toHex()] ?: error("vault AVL prover is not tracked")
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

    fun helper(vaultId: String): SigmaBridge.AvlInsertHelper = provers[vaultId] ?: error("vault AVL prover is not tracked")

    private fun currentDigest(helper: SigmaBridge.AvlInsertHelper): ByteArray =
        SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))

    private fun nonceKey(nonce: Long): ByteArray = longBytes(nonce + 1)
}
