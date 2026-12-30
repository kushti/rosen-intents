package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.ergoplatform.appkit.ColdErgoClient
import org.ergoplatform.appkit.NetworkType

class RosenDeploymentFactorySpec {
    @Test
    fun `pool genesis and vault genesis match tracked deployment schemas`() {
        val poolEnv = RosenFactoryContractSpec().FactoryEnvironment()
        val pool = RosenPoolDeployment(
            poolNftId = poolEnv.sourceIdHex,
            disputeTokenId = "ab".repeat(32),
            operatorTokenId = "cd".repeat(32),
            feeRecipientHash = poolEnv.backupRecipientHash().toHex(),
        )
        val poolGenesis = RosenDeploymentFactory.poolGenesis(
            poolEnv.indexer.manifest, pool, listOf(poolEnv.feeInput()), "poolGenesis", 1,
        )
        assertTrue(poolEnv.indexer.apply(poolGenesis))
        assertFalse(poolEnv.indexer.pools.getValue(poolEnv.sourceIdHex).formed)
        assertEquals(8L, poolEnv.indexer.pools.getValue(poolEnv.sourceIdHex).box.token(2).amount)
        assertEquals(RosenContractTiming.VOTING_PERIOD, poolEnv.indexer.pools.getValue(poolEnv.sourceIdHex).box.longs(6)[2])

        val vaultEnv = RosenFactoryContractSpec().FactoryEnvironment()
        val vault = RosenVaultDeployment(
            vaultNftId = vaultEnv.vaultIdBytes().toHex(),
            collateralTokenId = vaultEnv.collateralTokenIdBytes().toHex(),
            dealTokenId = vaultEnv.dealTokenIdBytes().toHex(),
            collateralAmount = 1_000_000,
            maxDeals = 100,
            valueNanoErg = 20_000_000,
            ownerPublicKey = RosenSchnorr.publicKey(vaultEnv.ownerBigInteger()).toHex(),
            backupRecipientHash = vaultEnv.backupRecipientHash().toHex(),
            attestationPoolNftId = vaultEnv.sourceIdHex,
        )
        val vaultGenesis = RosenDeploymentFactory.vaultGenesis(
            vaultEnv.indexer.manifest, vault, listOf(vaultEnv.feeInput()), "vaultGenesis", 20,
        )
        assertTrue(vaultEnv.indexer.apply(vaultGenesis))
        val tracked = vaultEnv.indexer.vaults.getValue(vaultEnv.vaultIdBytes().toHex()).box
        assertEquals(-1L, tracked.long(6))
        assertEquals(listOf(0L, 0L), tracked.longs(8))
    }

    @Test
    fun `admission builder passes real pool contracts indexer and AppKit prover`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        env.installPermits()
        val pool = env.preFormationPool().apply {
            box = box.copy(tokens = listOf(box.tokens[0], box.tokens[1], box.tokens[2].copy(amount = 7)))
        }
        env.indexer.pools[env.sourceIdHex] = pool
        val actionNft = env.indexer.manifest.admitOperatorActionNft
        env.indexer.registerActionGenesis(
            RosenBox("admit0", "admit", 1_000_000, 100, listOf(RosenToken(actionNft, 1)), emptyMap()), actionNft,
        )
        val funding = env.feeInput().copy(
            scriptHash = env.ownerTreeHash(),
            value = env.indexer.manifest.permitMinNanoErg + env.indexer.manifest.operatorErgStake,
            tokens = listOf(RosenToken(env.indexer.manifest.rsnTokenId, env.indexer.manifest.operatorRsnStake)),
        )
        val transaction = RosenDeploymentFactory.admitOperator(
            env.indexer, env.sourceIdHex, funding, 1, env.operatorBigInteger(1), "admit1", 1001,
        )
        val secrets = listOf(env.operatorSecret(0), env.operatorSecret(1))
        assertEquals(transaction.inputs[2].scriptHash, transaction.outputs[2].scriptHash)
        assertTrue(env.verifyAction(env.poolTree(), 0, transaction, byteVars = setOf(0), secrets = secrets))
        assertTrue(env.verifyAction(env.admitTree(), 2, transaction, byteVars = setOf(0, 1, 3, 12), secrets = secrets))

        val (trackerOut, permitOut, actionOut) = transaction.outputs
        val strayPermit = RosenBox("stray", "permit", 1_000_000, 1001, emptyList(), emptyMap())
        val reordered = transaction.copy(
            outputs = listOf(strayPermit, strayPermit, actionOut, permitOut, trackerOut),
            context = mapOf(
                0 to mapOf(0 to byteArrayOf(2)),
                2 to transaction.context.getValue(2) + mapOf(3 to byteArrayOf(3), 12 to byteArrayOf(4)),
            ),
        )
        assertTrue(env.verifyAction(env.poolTree(), 0, reordered, byteVars = setOf(0), secrets = secrets))
        assertTrue(env.verifyAction(env.admitTree(), 2, reordered, byteVars = setOf(0, 1, 3, 12), secrets = secrets))
        val snapshot = env.indexer.snapshot()
        assertTrue(env.indexer.apply(reordered))
        assertEquals("admit1:1", env.indexer.pools.getValue(env.sourceIdHex).permits[1]?.id)
        env.indexer.restore(snapshot)

        assertTrue(env.indexer.apply(transaction))
        assertEquals(2L, env.indexer.pools.getValue(env.sourceIdHex).box.longs(6)[0])
        assertEquals(1L, env.indexer.pools.getValue(env.sourceIdHex).permits[1]?.long(6))

        val unsigned = RosenAppkitTransactionBuilder(env.appkitAdapter(), NetworkType.MAINNET, env.ownerAddress(NetworkType.MAINNET)).build(
            transaction,
            mapOf(
                0 to RosenContextTypes(byteVariables = setOf(0, 1, 3, 12)),
                2 to RosenContextTypes(byteVariables = setOf(0, 1, 3, 12)),
            ),
        )
        val signed = ColdErgoClient(NetworkType.MAINNET, rosenColdParameters(NetworkType.MAINNET)).execute { ctx ->
            ctx.newProverBuilder()
                .withDLogSecret(env.operatorBigInteger(0))
                .withDLogSecret(env.operatorBigInteger(1))
                .build().sign(unsigned)
        }
        assertEquals(unsigned.id, signed.id)
        assertTrue(signed.toBytes().isNotEmpty())
    }

    @Test
    fun `final admission removes the empty operator token entry`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        env.installPermits()
        env.indexer.pools[env.sourceIdHex] = env.preFormationPool(7)
        val actionNft = env.indexer.manifest.admitOperatorActionNft
        env.indexer.registerActionGenesis(
            RosenBox("admit0", "admit", 1_000_000, 100, listOf(RosenToken(actionNft, 1)), emptyMap()), actionNft,
        )
        val funding = env.feeInput().copy(
            scriptHash = env.ownerTreeHash(),
            value = env.indexer.manifest.permitMinNanoErg + env.indexer.manifest.operatorErgStake,
            tokens = listOf(RosenToken(env.indexer.manifest.rsnTokenId, env.indexer.manifest.operatorRsnStake)),
        )
        val transaction = RosenDeploymentFactory.admitOperator(
            env.indexer, env.sourceIdHex, funding, 7, env.operatorBigInteger(7), "admit7", 1001,
        )
        assertEquals(2, transaction.outputs[0].tokens.size)
        assertTrue(transaction.outputs[0].tokens.all { it.amount > 0 })
        val secrets = List(8) { env.operatorSecret(it) }
        assertTrue(env.verifyAction(env.poolTree(), 0, transaction, byteVars = setOf(0), secrets = secrets))
        assertTrue(env.verifyAction(env.admitTree(), 2, transaction, byteVars = setOf(0, 1, 3, 12), secrets = secrets))
        assertTrue(env.indexer.apply(transaction))
        assertEquals(2, env.indexer.pools.getValue(env.sourceIdHex).box.tokens.size)
    }
}
