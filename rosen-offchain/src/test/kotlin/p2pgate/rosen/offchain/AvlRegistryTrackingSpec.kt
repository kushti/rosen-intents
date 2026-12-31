package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge

/** Protocol transitions pass the compiled contracts before replay; unrelated boxes test replay tolerance. */
class AvlRegistryTrackingSpec {
    private val env = RosenFactoryContractSpec().FactoryEnvironment()
    private val indexer = env.indexer
    private val vaultId = env.vaultIdBytes().toHex()
    private val poolId = env.sourceIdHex
    private val vaults = VaultAvlRegistry(indexer.manifest)
    private val pools = PoolAvlRegistry(indexer.manifest)
    private val registries = CompositeAvlRegistry(vaults, pools)
    private val vaultGenesis = indexer.vaults.getValue(vaultId).box.let { it.copy(registers = it.registers + (6 to LongValue(-1))) }
    private val poolGenesis = env.preFormationPool(0).box
    private val genesis = ChainTransaction("genesis", 1, emptyList(), emptyList(), listOf(vaultGenesis, poolGenesis))

    @Test
    fun `tracks nothing but genesis boxes at the pool and vault addresses`() {
        val strayId = "0e".repeat(32)
        val vault = vaultGenesis.copy(tokens = listOf(RosenToken(strayId, 1)) + vaultGenesis.tokens.drop(1))
        val pool = poolGenesis.copy(tokens = listOf(RosenToken(strayId, 1)) + poolGenesis.tokens.drop(1))
        val strays = listOf(
            vault.copy(tokens = emptyList()),
            vault.copy(registers = emptyMap()),
            vault.copy(registers = vault.registers + (5 to pool.registers.getValue(5))),
            vault.copy(registers = vault.registers + (6 to LongsValue(listOf(-1)))),
            pool.copy(tokens = emptyList()),
            pool.copy(tokens = pool.tokens + RosenToken("0c".repeat(32), 1)),
            pool.copy(tokens = pool.tokens.dropLast(1) + pool.token(2).copy(amount = 1)),
            pool.copy(registers = emptyMap()),
            pool.copy(registers = pool.registers + (4 to LongValue(0))),
            pool.copy(registers = pool.registers + (5 to vault.registers.getValue(5))),
            pool.copy(registers = pool.registers + (6 to LongsValue(emptyList()))),
        )

        registries.apply(genesis.copy(outputs = strays + genesis.outputs))
        assertContentEquals(vaultGenesis.tree(5), vaultTree())
        assertContentEquals(poolGenesis.tree(5), poolTree())
        assertFailsWith<IllegalStateException> { vaults.helper(strayId) }
        assertFailsWith<IllegalStateException> { pools.helper(strayId) }
    }

    @Test
    fun `skips a vault and a pool that are older than the first block of the synchronization`() {
        registries.apply(commit(nonce = 1))
        registries.apply(openDispute(deal(nonce = 0)))

        assertFailsWith<IllegalStateException> { vaults.helper(vaultId) }
        assertFailsWith<IllegalStateException> { pools.helper(poolId) }
    }

    @Test
    fun `follows a commit whose vault is not the first input`() {
        registries.apply(genesis)
        val commit = commit(nonce = 1).let {
            it.copy(
                inputs = listOf(env.feeInput()) + it.inputs,
                context = mapOf(0 to mapOf(0 to byteArrayOf(60)), 1 to it.context.getValue(0)),
                signatureLists = mapOf(1 to it.signatureLists.getValue(0)),
            )
        }
        assertTrue(env.verifyAction(env.vaultTree(), 1, commit, byteVars = setOf(0, 7)))

        registries.apply(commit)
        assertContentEquals(commit.outputs[0].tree(5), vaultTree())
    }

    @Test
    fun `keeps both trees when a vault takes back a disputed deal`() {
        registries.apply(genesis)
        val deal = env.withDisputeFlag(env.deal(status = 0), 1)
        val merge = RosenTransactionFactory.noDealMerge(indexer, deal, env.feeInput(), "merge", 1161, env.finalizedDispute(deal, result = 2))
        assertTrue(env.verifyAction(env.vaultTree(), 0, merge, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.poolTree(), 3, merge, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.noDealTree(), 2, merge, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.disputeTree(), 4, merge, byteVars = setOf(0, 1)))

        registries.apply(merge)
        assertContentEquals(merge.outputs[0].tree(5), vaultTree())
        assertContentEquals(merge.outputs[2].tree(5), poolTree())
    }

    @Test
    fun `follows a dispute whose tree mode is a variable of the action box only`() {
        registries.apply(genesis)
        val open = openDispute(deal(nonce = 0)).let { it.copy(context = it.context + mapOf(0 to mapOf(0 to byteArrayOf(13)), 2 to it.context.getValue(0))) }
        assertTrue(env.verifyOpenDispute(open))

        registries.apply(open)
        assertContentEquals(open.outputs[1].tree(5), poolTree())
    }

    @Test
    fun `keeps the tree when a deal is disputed for the second time in the same pool`() {
        registries.apply(genesis)
        val first = openDispute(deal(nonce = 0, destinationPoolId = env.sourcePoolIdBytes()))
        registries.apply(first)
        indexer.pools.getValue(poolId).box = first.outputs[1]
        val paid = first.outputs[0].let { it.copy(registers = it.registers + (7 to LongsValue(it.longs(7).toMutableList().also { numbers -> numbers[3] = 1 }))) }
        val helper = pools.helper(poolId).also { it.lookup(paid.disputeKey()) }
        val second = RosenTransactionFactory.openDispute(indexer, paid, env.feeInput(), 1, first.outputs[1].tree(5), helper.proof(), 1, "second", 1001)
        assertTrue(env.verifyOpenDispute(second))

        registries.apply(second)
        assertContentEquals(second.outputs[1].tree(5), poolTree())
    }

    @Test
    fun `keeps the tracked trees when a box with the same NFT has another tree`() {
        registries.apply(genesis)
        val commits = listOf(1L, 2L).map { nonce -> commit(nonce).also { indexer.vaults.getValue(vaultId).box = it.outputs[0] } }
        val disputes = listOf(0L, 1L).map { nonce -> openDispute(deal(nonce)).also { indexer.pools.getValue(poolId).box = it.outputs[1] } }

        registries.apply(commits[1])
        registries.apply(disputes[1])
        assertContentEquals(vaultGenesis.tree(5), vaultTree())
        assertContentEquals(poolGenesis.tree(5), poolTree())

        (commits + disputes).forEach(registries::apply)
        assertContentEquals(commits[1].outputs[0].tree(5), vaultTree())
        assertContentEquals(disputes[1].outputs[1].tree(5), poolTree())
    }

    @Test
    fun `skips incomplete spent boxes at the vault address`() {
        val manifest = indexer.manifest
        val registry = VaultAvlRegistry(manifest)
        val token = RosenToken("0d".repeat(32), 1)
        val stray = RosenBox("stray", manifest.vaultScriptHash, 1_000_000, 100, emptyList(), emptyMap())
        val genesisBox = stray.copy(tokens = listOf(token), registers = mapOf(5 to TreeValue(manifest.vaultEmptyTree), 6 to LongValue(-1)))
        registry.apply(ChainTransaction("genesis", 100, emptyList(), emptyList(), listOf(genesisBox)))

        for (box in listOf(stray, stray.copy(tokens = listOf(token)))) {
            for (variables in listOf(mapOf(0 to byteArrayOf(0)), mapOf(0 to byteArrayOf(0), 1 to byteArrayOf(1)))) {
                registry.apply(ChainTransaction("foreign", 1000, listOf(box), emptyList(), emptyList(), mapOf(0 to variables)))
            }
        }
        assertContentEquals(manifest.vaultEmptyTree, SigmaBridge.avlDigest(registry.helper(token.id).tree()))
    }

    @Test
    fun `does not advance a tracked vault when a foreign spend keeps its confirmed tree`() {
        registries.apply(genesis)
        val valid = commit(nonce = 1)
        val renewal = valid.copy(outputs = listOf(vaultGenesis.copy(id = "renewed")))

        registries.apply(renewal)
        assertContentEquals(vaultGenesis.tree(5), vaultTree())

        val negativeSelector = valid.copy(context = valid.context + (0 to (valid.context.getValue(0) + (0 to byteArrayOf(-1)))))
        registries.apply(negativeSelector)
        assertContentEquals(vaultGenesis.tree(5), vaultTree())

        val wrongNonce = valid.copy(outputs = valid.outputs.toMutableList().also {
            it[0] = it[0].copy(registers = it[0].registers + (6 to LongValue(valid.inputs[0].long(6))))
        })
        registries.apply(wrongNonce)
        assertContentEquals(vaultGenesis.tree(5), vaultTree())

        registries.apply(valid)
        val committedTree = vaultTree()
        registries.apply(ChainTransaction("vault-reset", 1001, listOf(valid.outputs[0]), emptyList(), listOf(vaultGenesis.copy(id = "fake-genesis"))))
        assertContentEquals(committedTree, vaultTree())
    }

    @Test
    fun `does not advance a tracked pool from incomplete or foreign dispute inputs`() {
        registries.apply(genesis)
        val valid = openDispute(deal(nonce = 0))
        val missingDealRegisters = valid.copy(inputs = valid.inputs.toMutableList().also { it[0] = it[0].copy(registers = emptyMap()) })
        val missingTrackerTree = valid.copy(inputs = valid.inputs.toMutableList().also { it[3] = it[3].copy(registers = emptyMap()) })
        val unchangedTree = valid.copy(outputs = valid.outputs.toMutableList().also { it[1] = it[1].copy(registers = it[1].registers + (5 to poolGenesis.registers.getValue(5))) })
        val foreignAction = valid.copy(inputs = valid.inputs.toMutableList().also { it[2] = it[2].copy(scriptHash = "foreign") })

        listOf(missingDealRegisters, missingTrackerTree, unchangedTree, foreignAction).forEach { transaction ->
            registries.apply(transaction)
            assertContentEquals(poolGenesis.tree(5), poolTree())
        }

        registries.apply(valid)
        val openedTree = poolTree()
        registries.apply(ChainTransaction("pool-reset", 1001, listOf(valid.outputs[1]), emptyList(), listOf(poolGenesis.copy(id = "fake-genesis"))))
        assertContentEquals(openedTree, poolTree())
    }

    @Test
    fun `pool replay rejects negative selectors and malformed insertions`() {
        registries.apply(genesis)
        val valid = openDispute(deal(nonce = 0))
        val negativeSelector = valid.copy(
            outputs = List(255) { env.feeInput().copy(id = "padding:$it") } + valid.outputs[1],
            context = valid.context + (2 to (valid.context.getValue(2) + (12 to byteArrayOf(-1)))),
        )
        registries.apply(negativeSelector)
        assertContentEquals(poolGenesis.tree(5), poolTree())
        assertPoolCanStillProve(valid.inputs[0])

        val unchanged = valid.outputs.toMutableList().also {
            it[1] = it[1].copy(registers = it[1].registers + (5 to poolGenesis.registers.getValue(5)))
        }
        val shortVaultId = valid.inputs[0].byteLists(6).toMutableList().also { it[0] = ByteArray(31) }
        val wrongKey = valid.copy(
            inputs = valid.inputs.toMutableList().also { it[0] = it[0].copy(registers = it[0].registers + (6 to BytesListValue(shortVaultId))) },
            outputs = unchanged,
        )
        val wrongOrigin = valid.copy(
            inputs = valid.inputs.toMutableList().also { it[0] = it[0].copy(registers = it[0].registers + (8 to BytesValue(ByteArray(31)))) },
            outputs = unchanged,
        )
        listOf(wrongKey, wrongOrigin).forEach { foreign ->
            registries.apply(foreign)
            assertContentEquals(poolGenesis.tree(5), poolTree())
            assertPoolCanStillProve(valid.inputs[0])
        }
    }

    private fun vaultTree(): ByteArray = tree(vaults.helper(vaultId))

    private fun poolTree(): ByteArray = tree(pools.helper(poolId))

    /** Confirms rejected foreign transactions neither altered the tracked tree nor polluted later proofs. */
    private fun assertPoolCanStillProve(deal: RosenBox) {
        val candidate = pools.helper(poolId)
        assertNull(candidate.lookupValue(deal.disputeKey()))
        candidate.insert(deal.disputeKey(), deal.originId())
        val proof = candidate.proof()
        val verifier = SigmaBridge.avlVerifier(poolGenesis.tree(5), proof, 40, 32)
        assertTrue(SigmaBridge.avlInsert(verifier, deal.disputeKey(), deal.originId()))
        assertContentEquals(SigmaBridge.avlVerifierDigest(verifier), tree(candidate))
    }

    private fun tree(helper: SigmaBridge.AvlInsertHelper): ByteArray = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))

    private fun commit(nonce: Long): ChainTransaction {
        val terms = RosenDealTerms(
            env.vaultIdBytes(), nonce, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        val (tree, proof) = env.commitTreeUpdate(terms)
        return RosenTransactionFactory.commit(
            indexer, terms, RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(terms.encode())),
            env.quorum(RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId)), tree, proof, "commit$nonce", 1000,
        ).also { assertTrue(env.verifyCommit(it)) }
    }

    private fun deal(nonce: Long, destinationPoolId: ByteArray = env.destinationPoolIdBytes()): RosenBox = env.deal(status = 0).let { deal ->
        val pools = deal.byteLists(6).toMutableList().also { it[2] = destinationPoolId }
        val box = deal.copy(registers = deal.registers + (6 to BytesListValue(pools)) + (7 to LongsValue(listOf(nonce) + deal.longs(7).drop(1))))
        box.copy(id = env.appkitAdapter().box(box).id().toHex())
    }

    private fun openDispute(deal: RosenBox): ChainTransaction {
        val (tree, proof) = env.disputeTreeUpdate(deal)
        return RosenTransactionFactory.openDispute(indexer, deal, env.feeInput(), 0, tree, proof, 0, "open", 1000).also { assertTrue(env.verifyOpenDispute(it)) }
    }
}
