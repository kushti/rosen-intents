package p2pgate.contracts

import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import org.junit.jupiter.api.Test
import scala.Tuple2
import sigma.AvlTree
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.DLogProtocol
import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun <A, B> poolT(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)
private fun poolReg(id: Int, value: EvaluatedValue<out SType>) = poolT(SigmaBridge.regId(id), value)
private fun poolLongs(vararg values: Long) = SigmaBridge.longCollConst(values.toList())
private fun poolBytes(values: List<ByteArray>) = SigmaBridge.bytesCollConst(values)
private fun poolU64(value: Long) = ByteBuffer.allocate(8).putLong(value).array()

val ROSEN_DEAL_ACTION_RESOURCES = listOf(
    "rosen_deal_source_report.es",
    "rosen_deal_open_dispute.es",
    "rosen_deal_no_deal_merge.es",
    "rosen_deal_service_merge.es",
    "rosen_deal_user_payout.es",
)

class RosenPoolSpec {
    @Test
    fun `pool contracts compile under both network prefixes and fit proposition limit`() {
        val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
        for (prefix in byteArrayOf(
            ContractParams.NETWORK_PREFIX_MAINNET,
            ContractParams.NETWORK_PREFIX_TESTNET,
        )) {
            val dealTree = ContractCompiler.compileResourceV6("rosen_deal.es", mapOf(
                "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
                "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
                "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
                "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
                "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
            ), prefix)
            val common = mapOf(
                "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
                "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(ByteArray(32)),
                "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
                "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
                "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
                "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
                "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
                "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 25 }),
                "OPERATOR_EXIT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 28 }),
                "TOP_UP_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 29 }),
            )
            for (resource in listOf("rosen_pool.es", "rosen_permit.es", "rosen_dispute.es", "rosen_pool_operator_exit.es", "rosen_pool_admit_operator.es", "rosen_pool_top_up.es")) {
                val tree = ContractCompiler.compileResourceV6(resource, common, prefix)
                assertTrue(tree.bytes().size <= 4096, "$resource is ${tree.bytes().size} bytes")
            }
        }
    }

    @Test
    fun `AdmitOperator admits an operator with unanimous signatures and rejects a missing signature`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 1)
        val newKey = env.operatorKey(1)
        val trackerOut = env.trackerCandidate(
            value = tracker.value(), keys = env.operatorKeys(2), formedCount = 2,
            disputeTokens = 100L, operatorTokens = 6L, tree = env.avl,
        )
        val permitOut = env.permitCandidate(1)
        val inputs = listOf(tracker, tracker, env.admissionBox)
        val outputs = listOf(trackerOut, permitOut, env.admissionOut())
        val poolVars = mapOf(0 to SigmaBridge.byteConst(0))
        val admissionVars = mapOf(
            0 to SigmaBridge.byteConst(2),
            1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(newKey),
            3 to SigmaBridge.byteConst(1),
            12 to SigmaBridge.byteConst(0),
        )
        assertTrue(env.verifyPool(tracker, inputs, outputs, poolVars, env.operators.take(2)))
        assertTrue(env.verifyAdmission(inputs, outputs, admissionVars, env.operators.take(2)))
        assertFalse(env.verifyAdmission(inputs, outputs, admissionVars, env.operators.take(1)))
    }

    @Test
    fun `AdmitOperator completes formation and rejects admission afterwards`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 7)
        val newKey = env.operatorKey(7)
        val inputs = listOf(tracker, tracker, env.admissionBox)
        val outputs = listOf(
            env.trackerCandidate(tracker.value(), env.operatorKeys(8), 8, 100L, 0L, env.avl),
            env.permitCandidate(7), env.admissionOut(),
        )
        val vars = mapOf(
            0 to SigmaBridge.byteConst(2), 1 to SigmaBridge.byteConst(7),
            2 to SigmaBridge.bytesConst(newKey), 3 to SigmaBridge.byteConst(1), 12 to SigmaBridge.byteConst(0),
        )
        assertTrue(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(2)), env.operators))
        assertTrue(env.verifyAdmission(inputs, outputs, vars, env.operators))

        val formed = env.tracker(formedCount = 8)
        assertFalse(env.verifyAdmission(listOf(formed, formed, env.admissionBox), outputs, vars, env.operators))
    }

    @Test
    fun `AdmitOperator rejects an occupied slot and wrong permit funding`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 1)
        val inputs = listOf(tracker, tracker, env.admissionBox)
        val permit = env.permitCandidate(1)
        val outputs = listOf(
            env.trackerCandidate(tracker.value(), env.operatorKeys(2), 2, 100L, 6L, env.avl),
            permit, env.admissionOut(),
        )
        val vars = mapOf(
            0 to SigmaBridge.byteConst(2), 1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(env.operatorKey(1)), 3 to SigmaBridge.byteConst(1), 12 to SigmaBridge.byteConst(0),
        )
        assertFalse(env.verifyAdmission(inputs, outputs, vars + (1 to SigmaBridge.byteConst(0)), env.operators.take(2)))
        val wrongPermit = SigmaBridge.candidate(
            permit.value() + 1L, permit.ergoTree(), permit.creationHeight(),
            permit.additionalTokens(), permit.additionalRegisters(),
        )
        assertFalse(env.verifyAdmission(inputs, listOf(outputs[0], wrongPermit, outputs[2]), vars, env.operators.take(2)))
    }

    @Test
    fun `AdmitOperator rejects a duplicate operator key`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 1)
        val inputs = listOf(tracker, tracker, env.admissionBox)
        val outputs = listOf(
            env.trackerCandidate(tracker.value(), env.operatorKeys(2), 2, 100L, 6L, env.avl),
            env.permitCandidate(1, key = env.operatorKey(0)),
            env.admissionOut(),
        )
        val poolVars = mapOf(0 to SigmaBridge.byteConst(0))
        val admissionVars = mapOf(
            0 to SigmaBridge.byteConst(2), 1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(env.operatorKey(0)), 3 to SigmaBridge.byteConst(1),
            12 to SigmaBridge.byteConst(0),
        )
        assertFalse(env.verifyAdmission(inputs, outputs, admissionVars, env.operators.take(2)))
    }

    @Test
    fun `OperatorExit returns collateral before formation and rejects exit after formation`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 1)
        val permit = env.permit(0)
        val trackerOut = env.trackerCandidate(
            tracker.value(), List(8) { ByteArray(0) }, 0, 100L, 8L, env.avl,
        )
        val ownerOut = env.ownerCandidate(permit)
        val inputs = listOf(tracker, permit, env.exitBox)
        val outputs = listOf(trackerOut, ownerOut, env.exitOut())
        val poolVars = mapOf(0 to SigmaBridge.byteConst(30), 1 to SigmaBridge.byteConst(1), 3 to SigmaBridge.byteConst(1))
        val permitVars = mapOf(0 to SigmaBridge.byteConst(10), 3 to SigmaBridge.byteConst(1))
        val exitVars = mapOf(0 to SigmaBridge.byteConst(32), 3 to SigmaBridge.byteConst(1), 12 to SigmaBridge.byteConst(0))
        assertTrue(env.verifyPool(tracker, inputs, outputs, poolVars, env.operators.take(1)))
        assertTrue(env.verifyPermit(permit, inputs, outputs, permitVars, env.operators.take(1)))
        assertTrue(env.verifyExit(inputs, outputs, exitVars, env.operators.take(1)))
        assertFalse(env.verifyPermit(permit, inputs, outputs, permitVars))
        assertFalse(env.verifyExit(inputs, outputs, exitVars, emptyList()))

        val wrongOwner = SigmaBridge.candidate(
            ownerOut.value(), env.driver.oracleTree, ownerOut.creationHeight(),
            ownerOut.additionalTokens(), ownerOut.additionalRegisters(),
        )
        val wrongOutputs = listOf(trackerOut, wrongOwner, env.exitOut())
        assertFalse(env.verifyPermit(permit, inputs, wrongOutputs, permitVars, env.operators.take(1)))
        assertFalse(env.verifyExit(inputs, wrongOutputs, exitVars, env.operators.take(1)))

        val formed = env.tracker(formedCount = 8)
        val formedInputs = listOf(formed, permit, env.exitBox)
        assertFalse(env.verifyPermit(permit, formedInputs, outputs, permitVars, env.operators.take(1)))
        assertFalse(env.verifyExit(formedInputs, outputs, exitVars, env.operators.take(1)))
    }

    @Test
    fun `TopUp adds ERG and rejects register changes`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val valid = env.trackerCandidate(tracker.value() + 1L, env.operatorKeys(8), 8, 100L, 0L, env.avl)
        val inputs = listOf(tracker, tracker, env.topupBox)
        val outputs = listOf(valid, env.topupOut())
        val vars = mapOf(0 to SigmaBridge.byteConst(40))
        val topupVars = mapOf(0 to SigmaBridge.byteConst(41), 12 to SigmaBridge.byteConst(0))
        assertTrue(env.verifyPool(tracker, inputs, outputs, vars))
        assertTrue(env.verifyTopup(inputs, outputs, topupVars))
        val unchanged = env.trackerCandidate(tracker.value(), env.operatorKeys(8), 8, 100L, 0L, env.avl)
        assertFalse(env.verifyTopup(inputs, listOf(unchanged, env.topupOut()), topupVars))
        val changed = env.trackerCandidate(tracker.value() + 1L, env.operatorKeys(8), 8, 99L, 0L, env.avl)
        val changedOutputs = listOf(changed, env.topupOut())
        assertFalse(env.verifyTopup(inputs, changedOutputs, topupVars))

        val modifiedAction = SigmaBridge.candidate(
            env.topupBox.value() - 1L, env.topupBox.ergoTree(), env.topupBox.creationHeight(),
            env.topupBox.additionalTokens(), env.topupBox.additionalRegisters(),
        )
        assertFalse(env.verifyPool(tracker, inputs, listOf(valid, modifiedAction), vars))
    }

    @Test
    fun `Vote accepts one signed vote and rejects replay`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permit = env.permit(0)
        val dispute = env.dispute()
        val digest = ByteArray(32) { 42 }
        val disputeOut = env.disputeCandidate(dispute, votes = env.votes(0, digest))
        val permitOut = env.permitCandidate(permit)
        val inputs = listOf(dispute, permit)
        val outputs = listOf(disputeOut, permitOut)
        val dataInputs = listOf(tracker)
        val disputeVars = mapOf(0 to SigmaBridge.byteConst(0), 1 to SigmaBridge.byteConst(0), 2 to SigmaBridge.bytesConst(digest))
        val permitVars = mapOf(0 to SigmaBridge.byteConst(1))
        assertTrue(env.verifyDispute(dispute, inputs, outputs, disputeVars, dataInputs = dataInputs))
        assertTrue(env.verifyPermit(permit, inputs, outputs, permitVars, env.operators.take(1), dataInputs = dataInputs))
        assertFalse(env.verifyPermit(permit, inputs, outputs, permitVars, dataInputs = dataInputs))
        assertFalse(env.verifyDispute(dispute, inputs, outputs, disputeVars, dataInputs = dataInputs, height = 1181))

        val changedPermit = SigmaBridge.candidate(
            permit.value() + 1L, permit.ergoTree(), permit.creationHeight(),
            permit.additionalTokens(), permit.additionalRegisters(),
        )
        assertFalse(env.verifyPermit(
            permit, inputs, listOf(disputeOut, changedPermit), permitVars,
            env.operators.take(1), dataInputs = dataInputs,
        ))

        val replayed = env.dispute(votes = env.votes(0, digest))
        assertFalse(env.verifyDispute(replayed, listOf(replayed, permit), outputs, disputeVars, dataInputs = dataInputs))
    }

    @Test
    fun `FinalizePaid requires five matching votes`() {
        val env = PoolEnvironment()
        val digest = ByteArray(32) { 42 }
        val votes = (0..4).map { digest } + listOf(ByteArray(0), ByteArray(0), ByteArray(0))
        val dispute = env.dispute(votes = votes)
        val output = env.disputeCandidate(dispute, result = 1L, finalHeight = 1000L, votes = votes, eventDigest = digest)
        val vars = mapOf(0 to SigmaBridge.byteConst(10), 1 to SigmaBridge.bytesConst(digest))
        assertTrue(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars))
        val insufficient = env.dispute(votes = votes.take(4) + List(4) { ByteArray(0) })
        assertFalse(env.verifyDispute(insufficient, listOf(insufficient), listOf(output), vars))
    }

    @Test
    fun `FinalizeNotPaid finalizes without quorum only after the deadline`() {
        val env = PoolEnvironment()
        val dispute = env.dispute()
        val output = env.disputeCandidate(dispute, result = 2L, finalHeight = 1181L)
        val vars = mapOf(0 to SigmaBridge.byteConst(20))
        assertTrue(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 1181))
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 1180))

        val digest = ByteArray(32) { 42 }
        val quorum = env.dispute(votes = (0..4).map { digest } + List(3) { ByteArray(0) })
        assertFalse(env.verifyDispute(quorum, listOf(quorum), listOf(output), vars, height = 1181))
    }

    @Test
    fun `Burn requires the delay and rejects token preservation`() {
        val env = PoolEnvironment()
        val dispute = env.dispute()
        val output = SigmaBridge.candidate(1_000_000L, env.driver.oracleTree, 1181, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())
        val vars = mapOf(0 to SigmaBridge.byteConst(40))
        assertTrue(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 789401))
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 789400))
        val withToken = SigmaBridge.candidate(
            1_000_000L, env.driver.oracleTree, 1181,
            SigmaBridge.tokens(listOf(poolT(env.disputeTokenId, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(withToken), vars, height = 789401))
    }
}

class PoolEnvironment {
    val driver = OracleFixture(activatedVersion = 3)
    val operators = List(8) { DLogProtocol.DLogProverInput(BigInteger.valueOf(it + 2L)) }
    private val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
    val poolId = ByteArray(32) { 2 }
    val disputeTokenId = ByteArray(32) { 14 }
    val operatorTokenId = ByteArray(32) { 13 }
    private val rsnTokenId = ByteArray(32) { 12 }
    private val vaultId = ByteArray(32) { 1 }
    private val dealId = ByteArray(32) { 42 }
    private val originId = ByteArray(32) { 43 }
    private val avlHelper = SigmaBridge.avlEmptyInsertOnly(40, 32)
    val avl: AvlTree = avlHelper.tree()

    fun insertProof(key: ByteArray, value: ByteArray): Pair<AvlTree, ByteArray> {
        avlHelper.insert(key, value)
        val proof = avlHelper.proof()
        return avl.updateDigest(SigmaBridge.collFrom(avlHelper.digest())) to proof
    }

    fun lookupProof(key: ByteArray): ByteArray {
        avlHelper.lookup(key)
        return avlHelper.proof()
    }

    val dealTree = ContractCompiler.compileResourceV6("rosen_deal.es", mapOf(
        "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
        "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
        "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
        "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
        "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
    ))
    val disputeTree = ContractCompiler.compileResourceV6("rosen_dispute.es", mapOf(
        "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
        "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
        "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
        "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
        "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
    ))
    private val permitTree = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(disputeTree.bytes())),
    ))
    val poolTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool.es", mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dealTree.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(disputeTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(actionNfts[0]),
        "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(actionNfts[1]),
        "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[2]),
        "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(actionNfts[3]),
        "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(actionNfts[4]),
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 25 }),
        "OPERATOR_EXIT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 28 }),
        "TOP_UP_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 29 }),
    ))
    val admissionTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
    ))
    val exitTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool_operator_exit.es", mapOf(
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
    ))
    val topupTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool_top_up.es")
    fun operatorKey(index: Int) = SigmaBridge.ecpEncoded(SigmaBridge.ecp(operators[index]), true)
    fun operatorKeys(count: Int) = List(8) { if (it < count) operatorKey(it) else ByteArray(0) }

    private val exitActionNft = ByteArray(32) { 28 }
    val exitBox = SigmaBridge.box(
        1_000_000L,
        exitTree,
        SigmaBridge.tokens(listOf(poolT(exitActionNft, 1L))),
        SigmaBridge.emptyRegs(),
        "b3".repeat(32), 0, 1000,
    )
    fun exitOut() = SigmaBridge.candidate(
        1_000_000L, exitTree, 1000,
        SigmaBridge.tokens(listOf(poolT(exitActionNft, 1L))), SigmaBridge.emptyRegs(),
    )

    private val admissionActionNft = ByteArray(32) { 25 }
    val admissionBox = SigmaBridge.box(
        1_000_000L, admissionTree,
        SigmaBridge.tokens(listOf(poolT(admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
        "b5".repeat(32), 0, 1000,
    )
    fun admissionOut() = SigmaBridge.candidate(
        1_000_000L, admissionTree, 1000,
        SigmaBridge.tokens(listOf(poolT(admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
    )

    private val topupActionNft = ByteArray(32) { 29 }
    val topupBox = SigmaBridge.box(
        1_000_000L, topupTree,
        SigmaBridge.tokens(listOf(poolT(topupActionNft, 1L))), SigmaBridge.emptyRegs(),
        "b4".repeat(32), 0, 1000,
    )
    fun topupOut() = SigmaBridge.candidate(
        1_000_000L, topupTree, 1000,
        SigmaBridge.tokens(listOf(poolT(topupActionNft, 1L))), SigmaBridge.emptyRegs(),
    )

    fun tracker(formedCount: Int = 8, tree: AvlTree = avl): ErgoBox = SigmaBridge.box(
        10_000_000L,
        poolTree,
        SigmaBridge.tokens(listOf(poolT(poolId, 1L), poolT(disputeTokenId, 100L), poolT(operatorTokenId, (8 - formedCount).toLong()))),
        SigmaBridge.regs(listOf(
            poolReg(4, poolBytes(operatorKeys(formedCount))),
            poolReg(5, SigmaBridge.avlConst(tree)),
            poolReg(6, poolLongs(formedCount.toLong(), 5L, 180L, 50_000L, 500_000_000_000L)),
            poolReg(7, SigmaBridge.bytesConst(ByteArray(32) { 11 })),
            poolReg(8, SigmaBridge.bytesConst(rsnTokenId)),
            poolReg(9, poolBytes(listOf(operatorTokenId, disputeTokenId))),
        )),
        "b0".repeat(32), 0, 1000,
    )

    fun trackerCandidate(
        value: Long,
        keys: List<ByteArray>,
        formedCount: Int,
        disputeTokens: Long,
        operatorTokens: Long,
        tree: AvlTree,
    ): ErgoBoxCandidate = SigmaBridge.candidate(
        value,
        poolTree,
        1000,
        SigmaBridge.tokens(listOf(poolT(poolId, 1L), poolT(disputeTokenId, disputeTokens), poolT(operatorTokenId, operatorTokens))),
        SigmaBridge.regs(listOf(
            poolReg(4, poolBytes(keys)),
            poolReg(5, SigmaBridge.avlConst(tree)),
            poolReg(6, poolLongs(formedCount.toLong(), 5L, 180L, 50_000L, 500_000_000_000L)),
            poolReg(7, SigmaBridge.bytesConst(ByteArray(32) { 11 })),
            poolReg(8, SigmaBridge.bytesConst(rsnTokenId)),
            poolReg(9, poolBytes(listOf(operatorTokenId, disputeTokenId))),
        )),
    )

    fun permit(index: Int): ErgoBox = SigmaBridge.box(
        500_001_000_000L,
        permitTree,
        SigmaBridge.tokens(listOf(poolT(operatorTokenId, 1L), poolT(rsnTokenId, 50_000L))),
        SigmaBridge.regs(listOf(
            poolReg(4, SigmaBridge.bytesConst(operatorKey(index))),
            poolReg(5, SigmaBridge.bytesConst(poolId)),
            poolReg(6, SigmaBridge.longConst(index.toLong())),
            poolReg(7, SigmaBridge.longConst(1000L)),
        )),
        "b1".repeat(32), 0, 1000,
    )

    fun permitCandidate(index: Int, key: ByteArray = operatorKey(index)): ErgoBoxCandidate = SigmaBridge.candidate(
        500_001_000_000L,
        permitTree,
        1000,
        SigmaBridge.tokens(listOf(poolT(operatorTokenId, 1L), poolT(rsnTokenId, 50_000L))),
        SigmaBridge.regs(listOf(
            poolReg(4, SigmaBridge.bytesConst(key)),
            poolReg(5, SigmaBridge.bytesConst(poolId)),
            poolReg(6, SigmaBridge.longConst(index.toLong())),
            poolReg(7, SigmaBridge.longConst(1000L)),
        )),
    )

    fun permitCandidate(permit: ErgoBox): ErgoBoxCandidate = SigmaBridge.candidate(
        permit.value(), permitTree, 1000, permit.additionalTokens(), permit.additionalRegisters(),
    )

    fun ownerCandidate(permit: ErgoBox): ErgoBoxCandidate = SigmaBridge.candidate(
        permit.value(),
        SigmaBridge.p2pkTree(operators[0].publicImage()),
        1000,
        SigmaBridge.tokens(listOf(poolT(rsnTokenId, 50_000L))),
        SigmaBridge.emptyRegs(),
    )

    fun dispute(
        result: Long = 0L,
        finalHeight: Long = 0L,
        votes: List<ByteArray> = List(8) { ByteArray(0) },
        eventDigest: ByteArray = ByteArray(0),
        origin: ByteArray = originId,
        dealKey: ByteArray = vaultId + poolU64(0L),
        reportKind: Long = 0L,
        poolId: ByteArray = this.poolId,
        dealId: ByteArray = this.dealId,
    ): ErgoBox = SigmaBridge.box(
        1_000_000L,
        disputeTree,
        SigmaBridge.tokens(listOf(poolT(disputeTokenId, 1L))),
        SigmaBridge.regs(listOf(
            poolReg(4, SigmaBridge.bytesConst(origin)),
            poolReg(5, SigmaBridge.bytesConst(dealKey)),
            poolReg(6, poolLongs(1000L, 1180L, reportKind, result, finalHeight)),
            poolReg(7, poolBytes(listOf(poolId, dealId))),
            poolReg(8, poolBytes(votes)),
            poolReg(9, SigmaBridge.bytesConst(eventDigest)),
        )),
        "b2".repeat(32), 0, 1000,
    )

    fun disputeCandidate(
        dispute: ErgoBox,
        result: Long = 0L,
        finalHeight: Long = 0L,
        votes: List<ByteArray> = List(8) { ByteArray(0) },
        eventDigest: ByteArray = ByteArray(0),
        reportKind: Long = 0L,
    ): ErgoBoxCandidate = SigmaBridge.candidate(
        dispute.value(),
        disputeTree,
        1000,
        dispute.additionalTokens(),
        SigmaBridge.regs(listOf(
            poolReg(4, dispute.additionalRegisters().apply(SigmaBridge.regId(4))),
            poolReg(5, dispute.additionalRegisters().apply(SigmaBridge.regId(5))),
            poolReg(6, poolLongs(1000L, 1180L, reportKind, result, finalHeight)),
            poolReg(7, dispute.additionalRegisters().apply(SigmaBridge.regId(7))),
            poolReg(8, poolBytes(votes)),
            poolReg(9, SigmaBridge.bytesConst(eventDigest)),
        )),
    )

    fun votes(index: Int, digest: ByteArray) = List(8) { if (it == index) digest else ByteArray(0) }

    fun verifyPool(
        box: ErgoBox,
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        secrets: List<DLogProtocol.DLogProverInput> = emptyList(),
        dataInputs: List<ErgoBox> = emptyList(),
        height: Int = 1000,
    ) = driver.verifySpend(poolTree, box, inputs, dataInputs, outputs, height, vars = vars, secrets = secrets)

    fun verifyPermit(
        box: ErgoBox,
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        secrets: List<DLogProtocol.DLogProverInput> = emptyList(),
        dataInputs: List<ErgoBox> = emptyList(),
        height: Int = 1000,
    ) = driver.verifySpend(permitTree, box, inputs, dataInputs, outputs, height, vars = vars, secrets = secrets)

    fun verifyAdmission(
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        secrets: List<DLogProtocol.DLogProverInput>,
    ) = driver.verifySpend(admissionTree, admissionBox, inputs, emptyList(), outputs, 1000, vars = vars, secrets = secrets)

    fun verifyExit(
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        secrets: List<DLogProtocol.DLogProverInput>,
    ) = driver.verifySpend(exitTree, exitBox, inputs, emptyList(), outputs, 1000, vars = vars, secrets = secrets)

    fun verifyTopup(
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
    ) = driver.verifySpend(topupTree, topupBox, inputs, emptyList(), outputs, 1000, vars = vars)

    fun verifyDispute(
        box: ErgoBox,
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        dataInputs: List<ErgoBox> = emptyList(),
        height: Int = 1000,
    ) = driver.verifySpend(disputeTree, box, inputs, dataInputs, outputs, height, vars = vars)
}
