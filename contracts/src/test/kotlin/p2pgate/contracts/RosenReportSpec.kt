package p2pgate.contracts

import org.bouncycastle.asn1.sec.SECNamedCurves
import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import org.junit.jupiter.api.Test
import scala.Tuple2
import sigma.AvlTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.DLogProtocol
import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun <A, B> reportT(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)
private fun reportReg(id: Int, value: EvaluatedValue<out SType>) = reportT(SigmaBridge.regId(id), value)
private fun reportLongs(vararg values: Long) = SigmaBridge.longCollConst(values.toList())
private fun reportBytes(values: List<ByteArray>) = SigmaBridge.bytesCollConst(values)
private fun reportU64(value: Long) = ByteBuffer.allocate(8).putLong(value).array()

class RosenReportSpec {
    @Test
    fun `CloseDispute rejects a direct report with an unrelated spent tracker`() {
        val env = ReportEnvironment()
        val deal = env.dealBox()
        val action = env.actionBox(0)
        val sourceTracker = env.pool.tracker()
        val extraPool = SigmaBridge.box(
            sourceTracker.value(), env.pool.poolTree,
            SigmaBridge.tokens(listOf(reportT(ByteArray(32) { 3 }, 1L), reportT(env.pool.disputeTokenId, 100L))),
            sourceTracker.additionalRegisters(), "d3".repeat(32), 0, 1000,
        )
        val feeInput = SigmaBridge.box(
            100_000_000L, env.pool.p2pkTreeForOperator(0), SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
            "d1".repeat(32), 0, 1000,
        )
        val inputs = listOf(deal, feeInput, action, extraPool)
        val outputs = listOf(
            env.dealOutSourceReport(deal, 990L), env.actionOut(0),
            SigmaBridge.candidate(
                109_000_000L, env.pool.p2pkTreeForOperator(0), 1000,
                extraPool.additionalTokens(), SigmaBridge.emptyRegs(),
            ),
            SigmaBridge.candidate(
                1_000_000L, env.pool.driver.p2pkTree, 1000,
                SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
            ),
        )
        val dataInputs = listOf(sourceTracker)
        val actionVars = env.actionVars(0, 1, mapOf(
            1 to SigmaBridge.byteConst(0),
            2 to SigmaBridge.bytesConst(env.eventDigest),
            3 to SigmaBridge.longConst(990L),
            4 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            5 to reportBytes(env.sourceSignatures(990L)),
            6 to SigmaBridge.byteConst(0),
        ))
        assertTrue(inputs.map { it.id().toList() }.distinct().size == inputs.size)
        assertTrue(inputs.sumOf { it.value() } == outputs.sumOf { it.value() })
        assertTrue(extraPool.additionalTokens() == outputs[2].additionalTokens())
        assertTrue(env.verifyDeal(deal, inputs, dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(1))))
        assertTrue(env.verifyAction(0, inputs, dataInputs, outputs, actionVars))
        assertTrue(env.pool.driver.verifySpend(
            env.pool.p2pkTreeForOperator(0), feeInput, inputs, dataInputs, outputs, 1000,
            secrets = listOf(env.pool.operators[0]),
        ))
        assertFalse(env.pool.verifyPool(extraPool, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(21), 1 to SigmaBridge.byteConst(2))))
    }

    @Test
    fun `SourceReport accepts a direct source report and rejects a bad signature`() {
        val env = ReportEnvironment()
        val deal = env.dealBox()
        val action = env.actionBox(0)
        val outputs = listOf(env.dealOutSourceReport(deal, 990L), env.actionOut(0))
        val dataInputs = listOf(env.pool.tracker())
        val good = env.actionVars(0, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(0),
            2 to SigmaBridge.bytesConst(env.eventDigest),
            3 to SigmaBridge.longConst(990L),
            4 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            5 to reportBytes(env.sourceSignatures(990L)),
            6 to SigmaBridge.byteConst(0),
        ))
        assertTrue(env.verifyDeal(deal, listOf(deal, deal, action), dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(1))))
        assertTrue(env.verifyAction(0, listOf(deal, deal, action), dataInputs, outputs, good))
        val bad = good + (5 to reportBytes(env.sourceSignatures(990L, wrong = true)))
        assertFalse(env.verifyAction(0, listOf(deal, deal, action), dataInputs, outputs, bad))
        env.verifyActionAuthenticationMutations(0, inputs = listOf(deal, deal, action), dataInputs, outputs, good)
    }

    @Test
    fun `SourceReport rejects malformed reports and invalid timing`() {
        val env = ReportEnvironment()
        val deal = env.dealBox()
        val action = env.actionBox(0)
        val outputs = listOf(env.dealOutSourceReport(deal, 990L), env.actionOut(0))
        val inputs = listOf(deal, deal, action)
        val dataInputs = listOf(env.pool.tracker())
        val good = env.actionVars(0, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(0),
            2 to SigmaBridge.bytesConst(env.eventDigest),
            3 to SigmaBridge.longConst(990L),
            4 to SigmaBridge.bytesConst(ByteArray(5) { it.toByte() }),
            5 to reportBytes(env.sourceSignatures(990L)),
            6 to SigmaBridge.byteConst(0),
        ))
        assertFalse(env.verifyAction(0, inputs, dataInputs, outputs, good + (3 to SigmaBridge.longConst(799L))))
        assertFalse(env.verifyAction(0, inputs, dataInputs, outputs, good + (3 to SigmaBridge.longConst(1001L))))
        assertFalse(env.verifyAction(0, inputs, dataInputs, outputs, good + (1 to SigmaBridge.byteConst(2))))
        assertFalse(env.verifyAction(0, inputs, dataInputs, outputs, good + (4 to SigmaBridge.bytesConst(ByteArray(5)))))
        assertFalse(env.verifyAction(0, inputs, dataInputs, outputs, good + (5 to reportBytes(env.sourceSignatures(990L).drop(1)))))
    }

    @Test
    fun `SourceReport consumes a source PAID dispute through CloseDispute`() {
        val env = ReportEnvironment()
        val deal = env.dealBox(origin = env.originId())
        val action = env.actionBox(0)
        val tracker = env.pool.tracker()
        val dispute = env.sourceDispute(deal, result = 1L)
        val inputs = listOf(deal, deal, action, tracker, dispute)
        val outputs = listOf(env.dealOutSourceReport(deal, 990L), env.actionOut(0), env.trackerOut(tracker, disputeTokens = 101L))
        val dataInputs = emptyList<ErgoBox>()
        val actionVars = env.actionVars(0, 1, mapOf(
            1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(env.eventDigest),
            3 to SigmaBridge.longConst(990L),
            6 to SigmaBridge.byteConst(0),
        ))
        val poolVars = mapOf(0 to SigmaBridge.byteConst(21), 1 to SigmaBridge.byteConst(2))
        val disputeVars = mapOf(0 to SigmaBridge.byteConst(30), 1 to SigmaBridge.byteConst(2))
        assertTrue(env.verifyDeal(deal, inputs, dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(1))))
        assertTrue(env.verifyAction(0, inputs, dataInputs, outputs, actionVars))
        assertTrue(env.pool.verifyPool(tracker, inputs, outputs, poolVars))
        assertTrue(env.pool.verifyDispute(dispute, inputs, outputs, disputeVars))

        val trackerOut = outputs[2]
        fun withTracker(candidate: ErgoBoxCandidate) = listOf(outputs[0], outputs[1], candidate)
        fun withRegister(index: Int, value: EvaluatedValue<out SType>) = SigmaBridge.candidate(
            trackerOut.value(), trackerOut.ergoTree(), 1000, trackerOut.additionalTokens(),
            SigmaBridge.regs((4..9).map { id ->
                reportReg(id, if (id == index) value else trackerOut.additionalRegisters().apply(SigmaBridge.regId(id)))
            }),
        )
        val wrongScript = SigmaBridge.candidate(
            trackerOut.value(), env.pool.driver.p2pkTree, 1000, trackerOut.additionalTokens(), trackerOut.additionalRegisters(),
        )
        val wrongValue = SigmaBridge.candidate(
            trackerOut.value() - 1L, trackerOut.ergoTree(), 1000, trackerOut.additionalTokens(), trackerOut.additionalRegisters(),
        )
        val wrongNft = SigmaBridge.candidate(
            trackerOut.value(), trackerOut.ergoTree(), 1000,
            SigmaBridge.tokens(listOf(reportT(ByteArray(32) { 99 }, 1L), reportT(env.pool.disputeTokenId, 101L))),
            trackerOut.additionalRegisters(),
        )
        val extraToken = SigmaBridge.candidate(
            trackerOut.value(), trackerOut.ergoTree(), 1000,
            SigmaBridge.tokens(listOf(
                reportT(env.pool.poolId, 1L), reportT(env.pool.disputeTokenId, 101L), reportT(ByteArray(32) { 15 }, 1L),
            )),
            trackerOut.additionalRegisters(),
        )
        for ((name, candidate) in listOf(
            "script" to wrongScript,
            "value" to wrongValue,
            "pool NFT" to wrongNft,
            "dispute token balance" to env.trackerOut(tracker, disputeTokens = 100L),
            "extra token" to extraToken,
        )) {
            assertFalse(env.pool.verifyPool(tracker, inputs, withTracker(candidate), poolVars), name)
        }
        val changedRegisters: Map<Int, EvaluatedValue<out SType>> = mapOf(
            4 to reportBytes(List(8) { ByteArray(33) }),
            5 to SigmaBridge.avlConst(SigmaBridge.avlEmptyInsertOnly().tree()),
            6 to reportLongs(7L, 5L, 180L, 50_000L, 500_000_000_000L),
            7 to SigmaBridge.bytesConst(ByteArray(32) { 7 }),
            8 to SigmaBridge.bytesConst(ByteArray(32) { 8 }),
            9 to reportBytes(listOf(env.pool.operatorTokenId, ByteArray(32) { 9 })),
        )
        for ((index, value) in changedRegisters) {
            assertFalse(env.pool.verifyPool(tracker, inputs, withTracker(withRegister(index, value)), poolVars), "R$index")
        }
        assertFalse(env.pool.verifyPool(tracker, inputs, outputs, poolVars + (1 to SigmaBridge.byteConst(0))))

        val wrong = env.sourceDispute(deal, result = 2L)
        assertTrue(env.verifyAction(0, listOf(deal, deal, action, tracker, wrong), dataInputs, outputs, actionVars))
        assertFalse(env.pool.verifyDispute(wrong, listOf(deal, deal, action, tracker, wrong), outputs, disputeVars))

        val wrongRefund = outputs.toMutableList()
        wrongRefund[2] = env.trackerOut(tracker, disputeTokens = 100L)
        assertFalse(env.pool.verifyDispute(dispute, inputs, wrongRefund, disputeVars))

        val wrongRelations = listOf(
            env.pool.dispute(result = 1L, finalHeight = 990L, origin = ByteArray(32) { 7 }, dealKey = env.dealKey(deal), eventDigest = env.eventDigest),
            env.pool.dispute(result = 1L, finalHeight = 990L, origin = env.originId(), dealKey = env.dealKey(deal), eventDigest = env.eventDigest, poolId = ByteArray(32) { 8 }),
            env.pool.dispute(result = 1L, finalHeight = 990L, origin = env.originId(), dealKey = env.dealKey(deal), eventDigest = env.eventDigest, dealId = ByteArray(32) { 9 }),
        )
        for (invalid in wrongRelations) {
            assertFalse(env.pool.verifyDispute(invalid, listOf(deal, deal, action, tracker, invalid), outputs, disputeVars))
        }
        val wrongPoolDispute = wrongRelations[1]
        assertFalse(env.pool.verifyPool(tracker, listOf(deal, deal, action, tracker, wrongPoolDispute), outputs, poolVars))
        assertFalse(env.pool.verifyPool(tracker, inputs.dropLast(1), outputs, poolVars))
        val wrongScriptDispute = SigmaBridge.box(
            dispute.value(), env.pool.driver.p2pkTree, dispute.additionalTokens(), dispute.additionalRegisters(), "e1".repeat(32), 0, 1000,
        )
        val wrongTokenDispute = SigmaBridge.box(
            dispute.value(), env.pool.disputeTree,
            SigmaBridge.tokens(listOf(reportT(ByteArray(32) { 99 }, 1L))), dispute.additionalRegisters(), "e2".repeat(32), 0, 1000,
        )
        val wrongAmountDispute = SigmaBridge.box(
            dispute.value(), env.pool.disputeTree,
            SigmaBridge.tokens(listOf(reportT(env.pool.disputeTokenId, 2L))), dispute.additionalRegisters(), "e3".repeat(32), 0, 1000,
        )
        for ((name, invalid) in listOf(
            "dispute script" to wrongScriptDispute,
            "dispute token id" to wrongTokenDispute,
            "dispute token amount" to wrongAmountDispute,
        )) {
            assertFalse(env.pool.verifyPool(tracker, listOf(deal, deal, action, tracker, invalid), outputs, poolVars), name)
        }
        val doubledNftTracker = SigmaBridge.box(
            tracker.value(), tracker.ergoTree(),
            SigmaBridge.tokens(listOf(reportT(env.pool.poolId, 2L), reportT(env.pool.disputeTokenId, 100L))),
            tracker.additionalRegisters(), "e4".repeat(32), 0, 1000,
        )
        val doubledNftOutput = SigmaBridge.candidate(
            trackerOut.value(), trackerOut.ergoTree(), 1000,
            SigmaBridge.tokens(listOf(reportT(env.pool.poolId, 2L), reportT(env.pool.disputeTokenId, 101L))),
            trackerOut.additionalRegisters(),
        )
        assertFalse(env.pool.verifyPool(
            doubledNftTracker, listOf(deal, deal, action, doubledNftTracker, dispute),
            withTracker(doubledNftOutput), poolVars,
        ), "pool NFT amount")
        val extraDisputeToken = SigmaBridge.box(
            dispute.value(), dispute.ergoTree(),
            SigmaBridge.tokens(listOf(reportT(env.pool.disputeTokenId, 1L), reportT(ByteArray(32) { 16 }, 1L))),
            dispute.additionalRegisters(), "e5".repeat(32), 0, 1000,
        )
        assertFalse(env.pool.verifyPool(
            tracker, listOf(deal, deal, action, tracker, extraDisputeToken), outputs, poolVars,
        ), "extra dispute token")
        val extraDisputeRef = SigmaBridge.box(
            dispute.value(), dispute.ergoTree(), dispute.additionalTokens(),
            SigmaBridge.regs((4..9).map { id ->
                reportReg(id, if (id == 7) reportBytes(listOf(env.pool.poolId, deal.id(), ByteArray(32) { 17 }))
                else dispute.additionalRegisters().apply(SigmaBridge.regId(id)))
            }),
            "e6".repeat(32), 0, 1000,
        )
        assertFalse(env.pool.verifyPool(
            tracker, listOf(deal, deal, action, tracker, extraDisputeRef), outputs, poolVars,
        ), "third dispute reference")
    }

    @Test
    fun `OpenDispute inserts a dispute and rejects an early opening`() {
        val env = ReportEnvironment()
        val deal = env.dealBox()
        val action = env.actionBox(1)
        val tracker = env.pool.tracker()
        val key = env.dealKey(deal)
        val origin = deal.id()
        val (inserted, proof) = env.pool.insertProof(key, origin)
        val verifier = SigmaBridge.avlVerifier(SigmaBridge.avlDigest(env.pool.avl), proof, 40, 32)
        assertTrue(SigmaBridge.avlInsert(verifier, key, origin))
        assertTrue(SigmaBridge.avlVerifierDigest(verifier).contentEquals(SigmaBridge.avlDigest(inserted)))
        val inputs = listOf(deal, deal, action, tracker)
        val dataInputs = listOf(env.vaultData())
        val outputs = listOf(
            env.dealOutOpenDispute(deal, 0L, origin),
            env.trackerOut(tracker, inserted, disputeTokens = 99L, valueIncrease = 0L),
            env.pendingDispute(deal, origin),
            env.actionOut(1),
        )
        val actionVars = env.actionVars(1, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(0), 2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.bytesConst(proof),
            4 to SigmaBridge.byteConst(0), 6 to SigmaBridge.byteConst(0), 12 to SigmaBridge.byteConst(1),
        ))
        val poolVars = mapOf(
            0 to SigmaBridge.byteConst(13), 1 to SigmaBridge.bytesConst(proof),
            2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.byteConst(0), 4 to SigmaBridge.byteConst(0),
        )
        assertTrue(env.verifyDeal(deal, inputs, dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(13))))
        assertTrue(env.verifyAction(1, inputs, dataInputs, outputs, actionVars))
        assertTrue(env.pool.verifyPool(tracker, inputs, outputs, poolVars))
        env.verifyActionAuthenticationMutations(1, inputs, dataInputs, outputs, actionVars)

        val early = env.dealBox(commitHeight = 1000L)
        assertFalse(env.verifyAction(1, listOf(early, deal, action, tracker), dataInputs, outputs, actionVars))

        val forming = env.pool.tracker(formedCount = 7)
        assertFalse(env.verifyAction(1, listOf(deal, deal, action, forming), dataInputs, outputs, actionVars))
    }

    @Test
    fun `OpenDispute inserts a destination dispute and rejects late opening`() {
        val env = ReportEnvironment()
        val deal = env.dealBox(status = 1L, sharedPool = true, origin = env.originId())
        val action = env.actionBox(1)
        val tracker = env.pool.tracker()
        val key = env.dealKey(deal)
        val origin = env.originId()
        val (inserted, proof) = env.pool.insertProof(key, origin)
        val inputs = listOf(deal, deal, action, tracker)
        val dataInputs = listOf(env.vaultData(sharedPool = true))
        val outputs = listOf(
            env.dealOutOpenDispute(deal, 1L, origin, inputFlags = 0L),
            env.trackerOut(tracker, inserted, disputeTokens = 99L, valueIncrease = 0L),
            env.pendingDispute(deal, origin, kind = 1L),
            env.actionOut(1),
        )
        val actionVars = env.actionVars(1, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(1), 2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.bytesConst(proof),
            4 to SigmaBridge.byteConst(0), 6 to SigmaBridge.byteConst(0), 12 to SigmaBridge.byteConst(1),
        ))
        assertTrue(env.verifyDeal(deal, inputs, dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(13))))
        assertTrue(env.verifyAction(1, inputs, dataInputs, outputs, actionVars))
        assertTrue(env.pool.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(13))))

        val late = env.dealBox(status = 1L, sharedPool = true, origin = origin, serviceDeadline = 999L)
        val lateOutputs = listOf(
            env.dealOutOpenDispute(late, 1L, origin, serviceDeadline = 999L, inputFlags = 0L),
            outputs[1], env.pendingDispute(late, origin, kind = 1L), outputs[3],
        )
        assertFalse(env.verifyAction(1, listOf(late, deal, action, tracker), dataInputs, lateOutputs, actionVars))
    }

    @Test
    fun `OpenDispute uses lookup for a shared pool and rejects a duplicate role dispute`() {
        val env = ReportEnvironment()
        val deal = env.dealBox(status = 1L, flags = 1L, sharedPool = true, origin = env.originId())
        val action = env.actionBox(1)
        val key = env.dealKey(deal)
        val origin = env.originId()
        val (inserted, _) = env.pool.insertProof(key, origin)
        val proof = env.pool.lookupProof(key)
        val tracker = env.pool.tracker(tree = inserted)
        val verifier = SigmaBridge.avlVerifier(SigmaBridge.avlDigest(inserted), proof, 40, 32)
        assertTrue(SigmaBridge.avlLookup(verifier, key).contentEquals(origin))
        val inputs = listOf(deal, deal, action, tracker)
        val dataInputs = listOf(env.vaultData(sharedPool = true))
        val outputs = listOf(
            env.dealOutOpenDispute(deal, 1L, origin),
            env.trackerOut(tracker, inserted, disputeTokens = 99L, valueIncrease = 0L),
            env.pendingDispute(deal, origin, kind = 1L),
            env.actionOut(1),
        )
        val actionVars = env.actionVars(1, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(1), 2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.bytesConst(proof),
            4 to SigmaBridge.byteConst(1), 6 to SigmaBridge.byteConst(0), 12 to SigmaBridge.byteConst(1),
        ))
        val poolVars = mapOf(
            0 to SigmaBridge.byteConst(13), 1 to SigmaBridge.bytesConst(proof),
            2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.byteConst(1), 4 to SigmaBridge.byteConst(1),
        )
        assertTrue(env.verifyDeal(deal, inputs, dataInputs, outputs, mapOf(0 to SigmaBridge.byteConst(13))))
        assertTrue(env.verifyAction(1, inputs, dataInputs, outputs, actionVars))
        assertFalse(env.verifyAction(1, inputs, dataInputs, outputs, actionVars + (3 to SigmaBridge.bytesConst(ByteArray(32)))))
        assertTrue(env.pool.verifyPool(tracker, inputs, outputs, poolVars))

        val duplicate = env.dealBox(status = 1L, flags = 2L, sharedPool = true, origin = origin)
        val duplicateOutputs = listOf(
            env.dealOutOpenDispute(duplicate, 1L, origin, inputFlags = 2L), outputs[1], env.pendingDispute(duplicate, origin, kind = 1L), outputs[3],
        )
        assertFalse(env.verifyAction(
            1, listOf(duplicate, deal, action, tracker), dataInputs, duplicateOutputs, actionVars,
        ))
    }

    @Test
    fun `OpenDispute rejects an invalid AVL proof`() {
        val env = ReportEnvironment()
        val deal = env.dealBox()
        val action = env.actionBox(1)
        val tracker = env.pool.tracker()
        val origin = deal.id()
        val inputs = listOf(deal, deal, action, tracker)
        val dataInputs = listOf(env.vaultData())
        val outputs = listOf(
            env.dealOutOpenDispute(deal, 0L, origin),
            env.trackerOut(tracker, env.pool.avl, disputeTokens = 99L, valueIncrease = 0L),
            env.pendingDispute(deal, origin),
            env.actionOut(1),
        )
        val actionVars = env.actionVars(1, outputs.size - 1, mapOf(
            1 to SigmaBridge.byteConst(0), 2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.bytesConst(ByteArray(32)),
            4 to SigmaBridge.byteConst(0), 6 to SigmaBridge.byteConst(0), 12 to SigmaBridge.byteConst(1),
        ))
        val poolVars = mapOf(
            0 to SigmaBridge.byteConst(13), 1 to SigmaBridge.bytesConst(ByteArray(32)),
            2 to SigmaBridge.byteConst(2), 3 to SigmaBridge.byteConst(0), 4 to SigmaBridge.byteConst(0),
        )
        assertFalse(env.verifyAction(1, inputs, dataInputs, outputs, actionVars))
    }
}

private class ReportEnvironment {
    val pool = PoolEnvironment()
    private val driver = pool.driver
    private val operators = pool.operators
    private val vaultId = ByteArray(32) { 1 }
    private val collateralTokenId = ByteArray(32) { 5 }
    private val dealTokenId = ByteArray(32) { 6 }
    private val backupHash = ByteArray(32) { 7 }
    private val uiHash = ByteArray(32) { 8 }
    private val originId = ByteArray(32) { 43 }
    private val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
    val eventDigest = ByteArray(32) { 42 }

    private val actionConstants = mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.dealTree.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.disputeTree.bytes())),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.poolTree.bytes())),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
    )
    private val actionTrees = ROSEN_DEAL_ACTION_RESOURCES.mapIndexed { action, resource ->
        ContractCompiler.compileResourceV6(
            resource, actionConstants + (ROSEN_DEAL_ACTION_NFT_CONSTANTS[action] to ConstValue.Bytes(actionNfts[action])),
        )
    }

    fun originId() = originId

    fun actionBox(action: Int) = SigmaBridge.box(
        1_000_000L, actionTrees[action],
        SigmaBridge.tokens(listOf(reportT(actionNfts[action], 1L))), SigmaBridge.emptyRegs(),
        "c$action".repeat(32), 0, 1000,
    )

    fun actionOut(action: Int) = SigmaBridge.candidate(
        1_000_000L, actionTrees[action], 1000,
        SigmaBridge.tokens(listOf(reportT(actionNfts[action], 1L))), SigmaBridge.emptyRegs(),
    )

    fun verifyActionAuthenticationMutations(
        action: Int,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
    ) = assertDealActionAuthenticationRejected(inputs, dataInputs, outputs) { self, mutatedInputs, mutatedOutputs ->
        driver.verifySpend(actionTrees[action], self, mutatedInputs, dataInputs, mutatedOutputs, 1000, vars = vars)
    }

    fun dealBox(
        status: Long = 0L,
        flags: Long = 0L,
        sharedPool: Boolean = false,
        commitHeight: Long = 800L,
        origin: ByteArray = ByteArray(0),
        serviceDeadline: Long = 1100L,
    ): ErgoBox {
        val destinationPool = if (sharedPool) pool.poolId else ByteArray(32) { 3 }
        return SigmaBridge.box(
            8_000_000L,
            pool.dealTree,
            SigmaBridge.tokens(listOf(reportT(dealTokenId, 1L), reportT(collateralTokenId, 100_000L))),
            SigmaBridge.regs(listOf(
                reportReg(4, SigmaBridge.bytesConst(ByteArray(32) { 42 })),
                reportReg(5, SigmaBridge.bytesConst(backupHash)),
                reportReg(6, reportBytes(listOf(vaultId, pool.poolId, destinationPool, ByteArray(32) { 4 }, uiHash))),
                reportReg(7, reportLongs(0L, 100_000L, commitHeight, status, serviceDeadline, 2_000_000L, flags)),
                reportReg(8, SigmaBridge.bytesConst(origin)),
            )),
            "c9".repeat(32), 0, 1000,
        )
    }

    fun dealKey(deal: ErgoBox) = vaultId + reportU64(0L)

    fun dealOutSourceReport(deal: ErgoBox, reportHeight: Long): ErgoBoxCandidate {
        val refs = deal.additionalRegisters().apply(SigmaBridge.regId(6))
        val updatedNumbers = reportLongs(0L, 100_000L, 800L, 1L, reportHeight + 180L, 2_000_000L, 0L)
        return SigmaBridge.candidate(
            deal.value(), pool.dealTree, 1000, deal.additionalTokens(),
            SigmaBridge.regs(listOf(
                reportReg(4, deal.additionalRegisters().apply(SigmaBridge.regId(4))),
                reportReg(5, deal.additionalRegisters().apply(SigmaBridge.regId(5))),
                reportReg(6, refs),
                reportReg(7, updatedNumbers),
                reportReg(8, deal.additionalRegisters().apply(SigmaBridge.regId(8))),
            )),
        )
    }

    fun dealOutOpenDispute(
        deal: ErgoBox,
        kind: Long,
        origin: ByteArray,
        serviceDeadline: Long = 1100L,
        inputFlags: Long = if (kind == 0L) 0L else 1L,
    ): ErgoBoxCandidate {
        return SigmaBridge.candidate(
            deal.value() - 1_000_000L,
            pool.dealTree,
            1000,
            deal.additionalTokens(),
            SigmaBridge.regs(listOf(
                reportReg(4, deal.additionalRegisters().apply(SigmaBridge.regId(4))),
                reportReg(5, deal.additionalRegisters().apply(SigmaBridge.regId(5))),
                reportReg(6, deal.additionalRegisters().apply(SigmaBridge.regId(6))),
                reportReg(7, reportLongs(
                    0L, 100_000L, 800L, kind, serviceDeadline, 2_000_000L,
                    inputFlags + if (kind == 0L) 1L else 2L,
                )),
                reportReg(8, SigmaBridge.bytesConst(origin)),
            )),
        )
    }

    fun vaultData(sharedPool: Boolean = false): ErgoBox = SigmaBridge.box(
        20_000_000L,
        driver.p2pkTree,
        SigmaBridge.tokens(listOf(reportT(vaultId, 1L), reportT(collateralTokenId, 1_000_000L), reportT(dealTokenId, 10L))),
        SigmaBridge.emptyRegs(),
        "d0".repeat(32), 0, 1000,
    )

    fun trackerOut(tracker: ErgoBox, tree: AvlTree = pool.avl, disputeTokens: Long = 100L, valueIncrease: Long = 1_000_000L) = pool.trackerCandidate(
        tracker.value() + valueIncrease,
        pool.operatorKeys(8), 8, disputeTokens, 0L, tree,
    )

    fun pendingDispute(deal: ErgoBox, origin: ByteArray, kind: Long = 0L): ErgoBoxCandidate = pool.disputeCandidate(
        pool.dispute(origin = origin, dealKey = dealKey(deal), reportKind = kind), reportKind = kind,
    )

    fun sourceDispute(deal: ErgoBox, result: Long): ErgoBox = pool.dispute(
        result = result,
        finalHeight = 990L,
        origin = originId,
        dealKey = dealKey(deal),
        eventDigest = eventDigest,
    )

    fun actionVars(action: Int, actionOutIndex: Int, others: Map<Int, EvaluatedValue<out SType>>) =
        others + (0 to SigmaBridge.byteConst(action * 10 + actionOutIndex))

    fun sourceSignatures(reportHeight: Long, wrong: Boolean = false): List<ByteArray> {
        val message = "RIP1".toByteArray() + pool.poolId + ByteArray(32) { 42 } + byteArrayOf(0) + eventDigest + reportU64(reportHeight)
        return operators.take(5).mapIndexed { index, operator ->
            ReportSchnorr.sign(operator.w(), if (wrong && index == 0) message + byteArrayOf(1) else message)
        }
    }

    fun verifyDeal(
        deal: ErgoBox,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
    ) = driver.verifySpend(pool.dealTree, deal, inputs, dataInputs, outputs, 1000, vars = vars)

    fun verifyAction(
        action: Int,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
    ) = driver.verifySpend(actionTrees[action], actionBox(action), inputs, dataInputs, outputs, 1000, vars = vars)

}

private object ReportSchnorr {
    private val curve = SECNamedCurves.getByName("secp256k1")
    private val order = curve.n

    fun sign(secret: BigInteger, message: ByteArray): ByteArray {
        val publicKey = curve.g.multiply(secret).normalize().getEncoded(true)
        var k = BigInteger.ONE
        while (true) {
            val r = curve.g.multiply(k).normalize().getEncoded(true)
            val e = BigInteger(1, SigmaBridge.blake2b256(r, message, publicKey)).mod(order)
            val z = k.add(e.multiply(secret)).mod(order)
            if (z.signum() > 0) return r + unsigned32(z)
            k = k.add(BigInteger.ONE)
        }
        error("unreachable")
    }

    private fun unsigned32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val payload = if (raw.size > 1 && raw[0] == 0.toByte()) raw.drop(1) else raw.toList()
        check(payload.size <= 32)
        return ByteArray(32 - payload.size) + payload.toByteArray()
    }
}
