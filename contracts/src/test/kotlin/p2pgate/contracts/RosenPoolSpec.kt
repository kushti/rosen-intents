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
import org.bouncycastle.asn1.sec.SECNamedCurves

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

val ROSEN_DEAL_ACTION_NFT_CONSTANTS = listOf(
    "SOURCE_REPORT_ACTION_NFT",
    "OPEN_DISPUTE_ACTION_NFT",
    "NO_DEAL_MERGE_ACTION_NFT",
    "SERVICE_MERGE_ACTION_NFT",
    "USER_PAYOUT_ACTION_NFT",
)

internal fun assertDealActionAuthenticationRejected(
    inputs: List<ErgoBox>,
    dataInputs: List<ErgoBox>,
    outputs: List<ErgoBoxCandidate>,
    verify: (ErgoBox, List<ErgoBox>, List<ErgoBoxCandidate>) -> Boolean,
) {
    val action = inputs[2]
    val actionNft = (action.additionalTokens().apply(0)._1() as sigma.Coll<*>).toArray() as ByteArray
    val invalidTokens = listOf(
        listOf(poolT(ByteArray(32) { 99 }, 1L)),
        listOf(poolT(actionNft, 2L)),
        listOf(poolT(actionNft, 1L), poolT(ByteArray(32) { 98 }, 1L)),
    )
    invalidTokens.forEach { tokens ->
        val invalid = SigmaBridge.box(
            action.value(), action.ergoTree(), SigmaBridge.tokens(tokens), SigmaBridge.emptyRegs(),
            "ae".repeat(32), 0, action.creationHeight(),
        )
        val mutatedInputs = inputs.toMutableList().also { it[2] = invalid }
        assertFalse(verify(invalid, mutatedInputs, outputs), "malformed action input accepted")
    }

    assertFalse(verify(action, inputs, outputs.dropLast(1)), "missing action output accepted")
    val relocated = outputs.dropLast(1) + outputs[0] + outputs.last()
    assertFalse(verify(action, inputs, relocated), "relocated action output accepted")
    val reduced = outputs.dropLast(1) + SigmaBridge.candidate(
        action.value() - 1L, action.ergoTree(), action.creationHeight(), action.additionalTokens(), action.additionalRegisters(),
    )
    assertFalse(verify(action, inputs, reduced), "reduced action ERG accepted")
    val wrongScript = outputs.dropLast(1) + SigmaBridge.candidate(
        action.value(), outputs[0].ergoTree(), action.creationHeight(), action.additionalTokens(), action.additionalRegisters(),
    )
    assertFalse(verify(action, inputs, wrongScript), "changed action script accepted")
    val wrongNft = outputs.dropLast(1) + SigmaBridge.candidate(
        action.value(), action.ergoTree(), action.creationHeight(),
        SigmaBridge.tokens(listOf(poolT(ByteArray(32) { 99 }, 1L))), action.additionalRegisters(),
    )
    assertFalse(verify(action, inputs, wrongNft), "changed action NFT accepted")
}

class RosenPoolSpec {
    @Test
    fun `pool contracts compile under both network prefixes and fit proposition limit`() {
        val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
        val dissolveNft = ByteArray(32) { 26 }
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
                "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
            )
            for (resource in listOf(
                "rosen_pool.es", "rosen_permit.es", "rosen_dispute.es",
                "rosen_pool_admit_operator.es", "rosen_pool_dissolve.es",
            )) {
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
        val poolVars = mapOf(0 to SigmaBridge.byteConst(2))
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
    fun `AdmitOperator rejects an occupied slot and malformed permit or tracker outputs`() {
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

        val wrongAssets = SigmaBridge.candidate(
            permit.value(), permit.ergoTree(), permit.creationHeight(),
            SigmaBridge.tokens(listOf(poolT(env.operatorTokenId, 2L), poolT(env.rsnTokenId, 50_000L))),
            permit.additionalRegisters(),
        )
        assertFalse(env.verifyAdmission(inputs, listOf(outputs[0], wrongAssets, outputs[2]), vars, env.operators.take(2)))

        val wrongRegisteredHeight = env.permitCandidate(1, registeredHeight = 999L)
        assertFalse(env.verifyAdmission(inputs, listOf(outputs[0], wrongRegisteredHeight, outputs[2]), vars, env.operators.take(2)))

        val wrongTrackerValue = env.trackerCandidate(
            tracker.value() + 1L, env.operatorKeys(2), 2, 100L, 6L, env.avl,
        )
        assertFalse(env.verifyAdmission(inputs, listOf(wrongTrackerValue, permit, outputs[2]), vars, env.operators.take(2)))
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
        val poolVars = mapOf(0 to SigmaBridge.byteConst(2))
        val admissionVars = mapOf(
            0 to SigmaBridge.byteConst(2), 1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(env.operatorKey(0)), 3 to SigmaBridge.byteConst(1),
            12 to SigmaBridge.byteConst(0),
        )
        assertFalse(env.verifyAdmission(inputs, outputs, admissionVars, env.operators.take(2)))
    }

    @Test
    fun `AdmitOperator rejects wrong action NFT and missing or weakened action preservation`() {
        val env = PoolEnvironment()
        val tracker = env.tracker(formedCount = 1)
        val trackerOut = env.trackerCandidate(
            value = tracker.value(), keys = env.operatorKeys(2), formedCount = 2,
            disputeTokens = 100L, operatorTokens = 6L, tree = env.avl,
        )
        val permitOut = env.permitCandidate(1)
        val outputs = listOf(trackerOut, permitOut, env.admissionOut())
        val inputs = listOf(tracker, tracker, env.admissionBox)
        val vars = mapOf(
            0 to SigmaBridge.byteConst(2), 1 to SigmaBridge.byteConst(1),
            2 to SigmaBridge.bytesConst(env.operatorKey(1)), 3 to SigmaBridge.byteConst(1),
            12 to SigmaBridge.byteConst(0),
        )
        val secrets = env.operators.take(2)
        assertTrue(env.verifyAdmission(inputs, outputs, vars, secrets))
        assertTrue(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(2)), secrets))
        val relocated = listOf(trackerOut, permitOut, trackerOut, outputs[2])
        assertFalse(env.verifyAdmission(inputs, relocated, vars, secrets))
        assertFalse(env.verifyPool(tracker, inputs, relocated, mapOf(0 to SigmaBridge.byteConst(2)), secrets))

        val wrongNft = ByteArray(32) { 27 }
        val wrongAction = SigmaBridge.box(
            1_000_000L, env.admissionTree,
            SigmaBridge.tokens(listOf(poolT(wrongNft, 1L))), SigmaBridge.emptyRegs(),
            "b8".repeat(32), 0, 1000,
        )
        val wrongActionOut = SigmaBridge.candidate(
            1_000_000L, env.admissionTree, 1000,
            SigmaBridge.tokens(listOf(poolT(wrongNft, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.driver.verifySpend(
            env.admissionTree, wrongAction, listOf(tracker, tracker, wrongAction),
            emptyList(), listOf(trackerOut, permitOut, wrongActionOut), 1000,
            vars = vars, secrets = secrets,
        ))

        val wrongAmount = SigmaBridge.box(
            1_000_000L, env.admissionTree,
            SigmaBridge.tokens(listOf(poolT(env.admissionActionNft, 2L))), SigmaBridge.emptyRegs(),
            "b9".repeat(32), 0, 1000,
        )
        val wrongAmountOut = SigmaBridge.candidate(
            1_000_000L, env.admissionTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.admissionActionNft, 2L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.driver.verifySpend(
            env.admissionTree, wrongAmount, listOf(tracker, tracker, wrongAmount),
            emptyList(), listOf(trackerOut, permitOut, wrongAmountOut), 1000,
            vars = vars, secrets = secrets,
        ))

        assertFalse(env.verifyAdmission(inputs, outputs.dropLast(1), vars, secrets))
        val weakenedValue = SigmaBridge.candidate(
            env.admissionBox.value() - 1L, env.admissionTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.verifyAdmission(inputs, listOf(trackerOut, permitOut, weakenedValue), vars, secrets))
        val weakenedScript = SigmaBridge.candidate(
            env.admissionBox.value(), env.driver.p2pkTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.verifyAdmission(inputs, listOf(trackerOut, permitOut, weakenedScript), vars, secrets))
        val weakenedTokens = SigmaBridge.candidate(
            env.admissionBox.value(), env.admissionTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.admissionActionNft, 1L), poolT(env.rsnTokenId, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.verifyAdmission(inputs, listOf(trackerOut, permitOut, weakenedTokens), vars, secrets))
    }

    @Test
    fun `pool core rejects retired TopUp action code and unknown actions`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val increased = env.trackerCandidate(tracker.value() + 1L, env.operatorKeys(8), 8, 100L, 0L, env.avl)
        val retiredNft = ByteArray(32) { 29 }
        val retiredTree = env.admissionBox.ergoTree()
        val retiredAction = SigmaBridge.box(
            1_000_000L, retiredTree,
            SigmaBridge.tokens(listOf(poolT(retiredNft, 1L))), SigmaBridge.emptyRegs(),
            "b4".repeat(32), 0, 1000,
        )
        val retiredOut = SigmaBridge.candidate(
            1_000_000L, retiredTree, 1000,
            SigmaBridge.tokens(listOf(poolT(retiredNft, 1L))), SigmaBridge.emptyRegs(),
        )
        val inputs = listOf(tracker, tracker, retiredAction)
        val outputs = listOf(increased, retiredOut)
        assertFalse(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(40))))
        assertFalse(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(30))))
        assertFalse(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(50))))
        assertFalse(env.verifyPool(tracker, inputs, listOf(increased), mapOf(0 to SigmaBridge.byteConst(0))))
    }

    @Test
    fun `DissolvePool burns tokens refunds all permits and returns tracker residual`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permits = (0..7).map { env.permit(it) }
        val feeInput = SigmaBridge.box(
            100_000_000L, env.p2pkTreeForOperator(0), SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
            "b7".repeat(32), 0, 1000,
        )
        val inputs = listOf(tracker, feeInput, env.dissolveBox) + permits
        val outputs = (0..7).map { env.refundCandidate(it) } +
            listOf(env.trackerResidualCandidate(), env.dissolveOut())
        val indices = listOf(0, 1, 2, 3, 4)
        val signatures = env.dissolveSignatures(indices)
        val vars = env.dissolveVars(indices, signatures)

        assertTrue(env.verifyDissolve(inputs, outputs, vars))
        assertTrue(env.verifyPool(tracker, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(30))))
        permits.forEachIndexed { index, permit ->
            assertTrue(env.verifyPermit(permit, inputs, outputs, emptyMap()), "permit $index dissolve branch")
        }
        assertTrue(env.driver.verifySpend(
            feeInput.ergoTree(), feeInput, inputs, emptyList(), outputs, 1000,
            secrets = listOf(env.operators[0]),
        ))
    }

    @Test
    fun `DissolvePool rejects missing extra or foreign permit inputs`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permits = (0..7).map { env.permit(it) }
        val indices = listOf(0, 1, 2, 3, 4)
        val vars = env.dissolveVars(indices, env.dissolveSignatures(indices))
        val outputs = (0..7).map { env.refundCandidate(it) } +
            listOf(env.trackerResidualCandidate(), env.dissolveOut())

        val missingPermit = listOf(tracker, env.feeInput, env.dissolveBox) + permits.dropLast(1)
        assertFalse(env.verifyDissolve(missingPermit, outputs, vars))

        val extraInput = listOf(tracker, env.feeInput, env.dissolveBox) + permits + env.feeInput
        assertFalse(env.verifyDissolve(extraInput, outputs, vars))

        val foreignPermitAtOne = listOf(tracker, env.foreignPermit(), env.dissolveBox) + permits
        assertFalse(env.verifyDissolve(foreignPermitAtOne, outputs, vars))
        assertTrue(env.verifyPermit(
            env.foreignPermit(), foreignPermitAtOne, outputs, emptyMap(),
        ))

        val swappedPermits = listOf(tracker, env.feeInput, env.dissolveBox) +
            listOf(permits[1], permits[0]) + permits.drop(2)
        assertFalse(env.verifyDissolve(swappedPermits, outputs, vars))

        val wrongAction = SigmaBridge.box(
            env.dissolveBox.value(), env.dissolveTree,
            SigmaBridge.tokens(listOf(poolT(ByteArray(32) { 27 }, 1L))), SigmaBridge.emptyRegs(),
            "b8".repeat(32), 0, 1000,
        )
        val wrongActionInputs = listOf(tracker, env.feeInput, wrongAction) + permits
        assertFalse(env.verifyDissolve(wrongActionInputs, outputs, vars, actionBox = wrongAction))
        assertFalse(env.verifyPermit(permits[0], wrongActionInputs, outputs, emptyMap()))
    }

    @Test
    fun `DissolvePool rejects wrong owner refunds and wrong stake`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permits = (0..7).map { env.permit(it) }
        val inputs = listOf(tracker, env.feeInput, env.dissolveBox) + permits
        val indices = listOf(0, 1, 2, 3, 4)
        val vars = env.dissolveVars(indices, env.dissolveSignatures(indices))
        val outputs = (0..7).map { env.refundCandidate(it) } +
            listOf(env.trackerResidualCandidate(), env.dissolveOut())

        val wrongOwner = outputs.toMutableList().also { it[0] = env.refundCandidate(0, ownerIndex = 1) }
        assertFalse(env.verifyDissolve(inputs, wrongOwner, vars))

        val wrongValue = outputs.toMutableList().also { it[3] = env.refundCandidate(3, value = 500_001_000_000L + 1L) }
        assertFalse(env.verifyDissolve(inputs, wrongValue, vars))

        val wrongStake = outputs.toMutableList().also {
            it[5] = SigmaBridge.candidate(
                500_001_000_000L, env.p2pkTreeForOperator(5), 1000,
                SigmaBridge.tokens(listOf(poolT(env.rsnTokenId, 50_001L))), SigmaBridge.emptyRegs(),
            )
        }
        assertFalse(env.verifyDissolve(inputs, wrongStake, vars))

        val nonP2pk = outputs.toMutableList().also {
            it[0] = SigmaBridge.candidate(
                500_001_000_000L, env.poolTree, 1000,
                SigmaBridge.tokens(listOf(poolT(env.rsnTokenId, 50_000L))), SigmaBridge.emptyRegs(),
            )
        }
        assertFalse(env.verifyDissolve(inputs, nonP2pk, vars))
    }

    @Test
    fun `DissolvePool requires five sorted valid operator signatures`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permits = (0..7).map { env.permit(it) }
        val inputs = listOf(tracker, env.feeInput, env.dissolveBox) + permits
        val outputs = (0..7).map { env.refundCandidate(it) } +
            listOf(env.trackerResidualCandidate(), env.dissolveOut())

        val four = listOf(0, 1, 2, 3)
        assertFalse(env.verifyDissolve(inputs, outputs, env.dissolveVars(four, env.dissolveSignatures(four))))

        val unsorted = listOf(0, 2, 1, 3, 4)
        assertFalse(env.verifyDissolve(inputs, outputs, env.dissolveVars(unsorted, env.dissolveSignatures(unsorted))))

        val duplicate = listOf(0, 0, 1, 2, 3)
        assertFalse(env.verifyDissolve(inputs, outputs, env.dissolveVars(duplicate, env.dissolveSignatures(duplicate))))

        val good = listOf(0, 1, 2, 3, 4)
        val goodSignatures = env.dissolveSignatures(good)
        val wrongMessage = DissolveSchnorr.sign(env.operators[0].w(), "wrong".encodeToByteArray())
        assertFalse(env.verifyDissolve(
            inputs, outputs, env.dissolveVars(good, listOf(wrongMessage) + goodSignatures.drop(1)),
        ))

        val wrongSigner = DissolveSchnorr.sign(env.operators[5].w(), env.dissolveMessage())
        assertFalse(env.verifyDissolve(
            inputs, outputs, env.dissolveVars(good, listOf(wrongSigner) + goodSignatures.drop(1)),
        ))

        val malformed = goodSignatures.toMutableList().also { it[2] = ByteArray(64) }
        assertFalse(env.verifyDissolve(inputs, outputs, env.dissolveVars(good, malformed)))
        assertFalse(env.verifyDissolve(inputs, outputs, env.dissolveVars(listOf(-1, 0, 1, 2, 3), goodSignatures)))
    }

    @Test
    fun `DissolvePool burns pool operator and dispute tokens and recreates its action`() {
        val env = PoolEnvironment()
        val tracker = env.tracker()
        val permits = (0..7).map { env.permit(it) }
        val inputs = listOf(tracker, env.feeInput, env.dissolveBox) + permits
        val indices = listOf(0, 1, 2, 3, 4)
        val vars = env.dissolveVars(indices, env.dissolveSignatures(indices))
        val base = (0..7).map { env.refundCandidate(it) } +
            listOf(env.trackerResidualCandidate(), env.dissolveOut())

        for (tokenId in listOf(env.poolId, env.operatorTokenId, env.disputeTokenId)) {
            val leaked = base + SigmaBridge.candidate(
                1_000_000L, env.driver.p2pkTree, 1000,
                SigmaBridge.tokens(listOf(poolT(tokenId, 1L))), SigmaBridge.emptyRegs(),
            )
            assertFalse(env.verifyDissolve(inputs, leaked, vars), "leaked protocol token")
        }

        val wrongResidual = base.toMutableList().also { it[8] = env.trackerResidualCandidate(10_000_001L) }
        assertFalse(env.verifyDissolve(inputs, wrongResidual, vars))

        val residualWithToken = base.toMutableList().also {
            it[8] = SigmaBridge.candidate(
                10_000_000L, env.feeRecipientTree, 1000,
                SigmaBridge.tokens(listOf(poolT(env.rsnTokenId, 1L))), SigmaBridge.emptyRegs(),
            )
        }
        assertFalse(env.verifyDissolve(inputs, residualWithToken, vars))
        assertTrue(env.verifyDissolve(inputs, base, vars), "action recreation rejected")
        assertFalse(env.verifyDissolve(inputs, base.dropLast(1), vars), "burned action NFT")
        val change = SigmaBridge.candidate(1_000_000L, env.driver.p2pkTree, 1000, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())
        assertTrue(env.verifyDissolve(inputs, base + change, vars), "change after the action rejected")
        assertFalse(env.verifyDissolve(inputs, base.dropLast(1) + change + env.dissolveOut(), vars), "action successor after output 9")

        val escapedAction = SigmaBridge.candidate(
            env.dissolveBox.value(), env.p2pkTreeForOperator(0), 1000,
            SigmaBridge.tokens(listOf(poolT(env.dissolveNft, 1L))), SigmaBridge.emptyRegs(),
        )
        val extraActionToken = SigmaBridge.candidate(
            env.dissolveBox.value(), env.dissolveTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.dissolveNft, 1L), poolT(ByteArray(32) { 99 }, 1L))), SigmaBridge.emptyRegs(),
        )
        val underfundedAction = SigmaBridge.candidate(
            env.dissolveBox.value() - 1L, env.dissolveTree, 1000,
            SigmaBridge.tokens(listOf(poolT(env.dissolveNft, 1L))), SigmaBridge.emptyRegs(),
        )
        for ((name, output) in listOf(
            "action script" to escapedAction,
            "action token vector" to extraActionToken,
            "action value" to underfundedAction,
        )) {
            assertFalse(env.verifyDissolve(inputs, base.dropLast(1) + output, vars), name)
        }
        assertFalse(env.verifyDissolve(inputs, base + env.dissolveOut(), vars), "two action successors")

        val wrongRecipient = base.toMutableList().also {
            it[8] = SigmaBridge.candidate(10_000_000L, env.driver.p2pkTree, 1000, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())
        }
        assertFalse(env.verifyDissolve(inputs, wrongRecipient, vars))
        assertFalse(env.verifyDissolve(inputs, base.take(8), vars))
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
        assertFalse(env.verifyPermit(
            permit, inputs, outputs, mapOf(0 to SigmaBridge.byteConst(11)),
            env.operators.take(1), dataInputs = dataInputs,
        ))
        assertFalse(env.verifyPermit(permit, inputs, outputs, permitVars, dataInputs = dataInputs))
        assertFalse(env.verifyPermit(
            permit, inputs, outputs, permitVars, env.operators.take(1),
            dataInputs = listOf(env.tracker(formedCount = 7)),
        ))
        assertFalse(env.verifyDispute(dispute, inputs, outputs, disputeVars, dataInputs = dataInputs, height = 1181))

        val foreignDispute = env.dispute(poolId = ByteArray(32) { 9 })
        val foreignOut = env.disputeCandidate(foreignDispute, votes = env.votes(0, digest))
        assertFalse(env.verifyPermit(
            permit, listOf(foreignDispute, permit), listOf(foreignOut, permitOut), permitVars,
            env.operators.take(1), dataInputs = dataInputs,
        ))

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
        val wrongDigestOutput = env.disputeCandidate(
            dispute, result = 1L, finalHeight = 1000L, votes = votes, eventDigest = ByteArray(32) { 43 },
        )
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(wrongDigestOutput), vars))

        val insufficientVotes = votes.take(4) + List(4) { ByteArray(0) }
        val insufficient = env.dispute(votes = insufficientVotes)
        val insufficientOutput = env.disputeCandidate(
            insufficient, result = 1L, finalHeight = 1000L, votes = insufficientVotes, eventDigest = digest,
        )
        assertFalse(env.verifyDispute(insufficient, listOf(insufficient), listOf(insufficientOutput), vars))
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
        val quorumVotes = (0..4).map { digest } + List(3) { ByteArray(0) }
        val quorum = env.dispute(votes = quorumVotes)
        val quorumOutput = env.disputeCandidate(quorum, result = 2L, finalHeight = 1181L, votes = quorumVotes)
        assertFalse(env.verifyDispute(quorum, listOf(quorum), listOf(quorumOutput), vars, height = 1181))
    }

    @Test
    fun `Burn requires the delay and rejects token preservation`() {
        val env = PoolEnvironment()
        val dispute = env.dispute()
        val output = SigmaBridge.candidate(1_000_000L, env.driver.p2pkTree, 1181, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())
        val vars = mapOf(0 to SigmaBridge.byteConst(40))
        assertTrue(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 789401))
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(output), vars, height = 789400))
        val withToken = SigmaBridge.candidate(
            1_000_000L, env.driver.p2pkTree, 1181,
            SigmaBridge.tokens(listOf(poolT(env.disputeTokenId, 1L))), SigmaBridge.emptyRegs(),
        )
        assertFalse(env.verifyDispute(dispute, listOf(dispute), listOf(withToken), vars, height = 789401))
    }
}

class PoolEnvironment {
    val driver = RosenContractFixture(activatedVersion = 3)
    val operators = List(8) { DLogProtocol.DLogProverInput(BigInteger.valueOf(it + 2L)) }
    private val actionNfts = (0..4).map { action -> ByteArray(32) { (20 + action).toByte() } }
    val admissionActionNft = ByteArray(32) { 25 }
    val poolId = ByteArray(32) { 2 }
    val disputeTokenId = ByteArray(32) { 14 }
    val operatorTokenId = ByteArray(32) { 13 }
    val rsnTokenId = ByteArray(32) { 12 }
    val dissolveNft = ByteArray(32) { 26 }
    val trackerId = "b0".repeat(32)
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
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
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
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(admissionActionNft),
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
    ))
    val admissionTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(admissionActionNft),
    ))
    val dissolveTree: ErgoTree = ContractCompiler.compileResourceV6("rosen_pool_dissolve.es", mapOf(
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
    ))
    fun operatorKey(index: Int) = SigmaBridge.ecpEncoded(SigmaBridge.ecp(operators[index]), true)
    fun operatorKeys(count: Int) = List(8) { if (it < count) operatorKey(it) else ByteArray(0) }

    val admissionBox = SigmaBridge.box(
        1_000_000L, admissionTree,
        SigmaBridge.tokens(listOf(poolT(admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
        "b5".repeat(32), 0, 1000,
    )
    fun admissionOut() = SigmaBridge.candidate(
        1_000_000L, admissionTree, 1000,
        SigmaBridge.tokens(listOf(poolT(admissionActionNft, 1L))), SigmaBridge.emptyRegs(),
    )

    val dissolveBox = SigmaBridge.box(
        1_000_000L, dissolveTree,
        SigmaBridge.tokens(listOf(poolT(dissolveNft, 1L))), SigmaBridge.emptyRegs(),
        "b6".repeat(32), 0, 1000,
    )
    fun dissolveOut() = SigmaBridge.candidate(
        1_000_000L, dissolveTree, 1000,
        SigmaBridge.tokens(listOf(poolT(dissolveNft, 1L))), SigmaBridge.emptyRegs(),
    )
    val feeInput: ErgoBox = SigmaBridge.box(
        100_000_000L, driver.p2pkTree, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
        "b7".repeat(32), 0, 1000,
    )
    val feeRecipientTree: ErgoTree = SigmaBridge.p2pkTree(operators[0].publicImage())
    fun p2pkTreeForOperator(index: Int): ErgoTree = SigmaBridge.p2pkTree(operators[index].publicImage())
    fun refundCandidate(index: Int, value: Long = 500_001_000_000L, ownerIndex: Int = index): ErgoBoxCandidate =
        SigmaBridge.candidate(
            value, p2pkTreeForOperator(ownerIndex), 1000,
            SigmaBridge.tokens(listOf(poolT(rsnTokenId, 50_000L))), SigmaBridge.emptyRegs(),
        )
    fun trackerResidualCandidate(value: Long = 10_000_000L): ErgoBoxCandidate =
        SigmaBridge.candidate(value, feeRecipientTree, 1000, SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs())

    fun tracker(formedCount: Int = 8, tree: AvlTree = avl): ErgoBox = SigmaBridge.box(
        10_000_000L,
        poolTree,
        SigmaBridge.tokens(listOf(poolT(poolId, 1L), poolT(disputeTokenId, 100L)) +
            if (formedCount < 8) listOf(poolT(operatorTokenId, (8 - formedCount).toLong())) else emptyList()),
        SigmaBridge.regs(listOf(
            poolReg(4, poolBytes(operatorKeys(formedCount))),
            poolReg(5, SigmaBridge.avlConst(tree)),
            poolReg(6, poolLongs(formedCount.toLong(), 5L, 180L, 50_000L, 500_000_000_000L)),
            poolReg(7, SigmaBridge.bytesConst(SigmaBridge.blake2b256(feeRecipientTree.bytes()))),
            poolReg(8, SigmaBridge.bytesConst(rsnTokenId)),
            poolReg(9, poolBytes(listOf(operatorTokenId, disputeTokenId))),
        )),
        trackerId, 0, 1000,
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
        SigmaBridge.tokens(listOf(poolT(poolId, 1L), poolT(disputeTokenId, disputeTokens)) +
            if (operatorTokens > 0) listOf(poolT(operatorTokenId, operatorTokens)) else emptyList()),
        SigmaBridge.regs(listOf(
            poolReg(4, poolBytes(keys)),
            poolReg(5, SigmaBridge.avlConst(tree)),
            poolReg(6, poolLongs(formedCount.toLong(), 5L, 180L, 50_000L, 500_000_000_000L)),
            poolReg(7, SigmaBridge.bytesConst(SigmaBridge.blake2b256(feeRecipientTree.bytes()))),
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
        "b1".repeat(31) + "%02x".format(index), 0, 1000,
    )

    fun foreignPermit(): ErgoBox = SigmaBridge.box(
        500_001_000_000L, permitTree,
        SigmaBridge.tokens(listOf(poolT(operatorTokenId, 1L), poolT(rsnTokenId, 50_000L))),
        SigmaBridge.regs(listOf(
            poolReg(4, SigmaBridge.bytesConst(operatorKey(0))),
            poolReg(5, SigmaBridge.bytesConst(poolId)),
            poolReg(6, SigmaBridge.longConst(0L)),
            poolReg(7, SigmaBridge.longConst(1000L)),
        )),
        "c0".repeat(32), 0, 1000,
    )

    fun permitCandidate(index: Int, key: ByteArray = operatorKey(index), registeredHeight: Long = 1000L): ErgoBoxCandidate = SigmaBridge.candidate(
        500_001_000_000L,
        permitTree,
        1000,
        SigmaBridge.tokens(listOf(poolT(operatorTokenId, 1L), poolT(rsnTokenId, 50_000L))),
        SigmaBridge.regs(listOf(
            poolReg(4, SigmaBridge.bytesConst(key)),
            poolReg(5, SigmaBridge.bytesConst(poolId)),
            poolReg(6, SigmaBridge.longConst(index.toLong())),
            poolReg(7, SigmaBridge.longConst(registeredHeight)),
        )),
    )

    fun permitCandidate(permit: ErgoBox): ErgoBoxCandidate = SigmaBridge.candidate(
        permit.value(), permitTree, 1000, permit.additionalTokens(), permit.additionalRegisters(),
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

    fun dissolveMessage(tracker: ErgoBox = tracker()): ByteArray =
        "RPD1".encodeToByteArray() + poolId + tracker.id()

    fun dissolveSignatures(indices: List<Int> = listOf(0, 1, 2, 3, 4), tracker: ErgoBox = tracker()): List<ByteArray> =
        indices.map { DissolveSchnorr.sign(operators[it].w(), dissolveMessage(tracker)) }

    fun dissolveVars(indices: List<Int> = listOf(0, 1, 2, 3, 4), signatures: List<ByteArray>): Map<Int, EvaluatedValue<out SType>> =
        mapOf(
            0 to SigmaBridge.byteConst(30),
            1 to SigmaBridge.bytesConst(indices.map { it.toByte() }.toByteArray()),
            2 to SigmaBridge.bytesCollConst(signatures),
        )

    fun verifyDissolve(
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        height: Int = 1000,
        actionBox: ErgoBox = dissolveBox,
    ) = driver.verifySpend(dissolveTree, actionBox, inputs, emptyList(), outputs, height, vars = vars)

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

    fun verifyDispute(
        box: ErgoBox,
        inputs: List<ErgoBox>,
        outputs: List<ErgoBoxCandidate>,
        vars: Map<Int, EvaluatedValue<out SType>>,
        dataInputs: List<ErgoBox> = emptyList(),
        height: Int = 1000,
    ) = driver.verifySpend(disputeTree, box, inputs, dataInputs, outputs, height, vars = vars)
}

private object DissolveSchnorr {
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
