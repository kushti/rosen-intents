package p2pgate.contracts

import java.util.Base64
import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.DLogProtocol
import sigmastate.crypto.SigmaProtocolPrivateInput

class RosenContractFixture(
    private val activatedVersion: Byte = ACTIVATED_VERSION,
) {
    private val key: DLogProtocol.DLogProverInput = SigmaBridge.dlogRandom()

    val p2pkTree: ErgoTree = ContractCompiler.compile(
        "proveDlog(decodePoint(fromBase64(\"${Base64.getEncoder().encodeToString(SigmaBridge.ecpEncoded(SigmaBridge.ecp(key), true))}\")))",
    )

    fun verifySpend(
        tree: ErgoTree,
        selfBox: ErgoBox,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox> = emptyList(),
        outputs: List<ErgoBoxCandidate>,
        height: Int,
        timestampMs: Long = NOW_MS,
        vars: Map<Int, EvaluatedValue<out SType>> = emptyMap(),
        secrets: List<SigmaProtocolPrivateInput<*>> = emptyList(),
    ): Boolean {
        val ext = SigmaBridge.contextExtension(vars)
        val extIndex = inputs.indexOf(selfBox)
        val tx = SigmaBridge.unsignedTxWithExt(inputs, dataInputs, outputs, ext, extIndex)
        val miner = SigmaBridge.groupElement(SigmaBridge.ecp(key))
        val preHeader = TestPreHeader(timestampMs, height, miner)
        val ctx = SigmaBridge.contextWithPreHeader(
            preHeader,
            SigmaBridge.indexedSeq(inputs), SigmaBridge.indexedSeq(dataInputs),
            tx, extIndex, SigmaBridge.contextExtension(vars), activatedVersion,
        )
        val msg = tx.messageToSign()
        val pr0 = try {
            if (secrets.isEmpty()) {
                SigmaBridge.proverResultEmpty()
            } else {
                SigmaBridge.prove(TestProver(secrets), tree, ctx, msg).get()
            }
        } catch (e: Throwable) {
            if (System.getProperty("p2pgate.debug") != null) {
                println("DEBUG prove/reduce failure: ${e.message}")
            }
            return false
        }
        val pr = sigma.interpreter.ProverResult(pr0.proof(), ext)
        val ok = SigmaBridge.verify(tree, ctx, pr, msg)
        if (!ok && System.getProperty("p2pgate.debug") != null) {
            println("DEBUG verify false: ${SigmaBridge.verifyDetail(tree, ctx, pr, msg)}; proofBytes=${pr.proof().size}")
        }
        return ok
    }

    companion object {
        const val NOW_MS: Long = 1_700_000_000_000L
        const val ACTIVATED_VERSION: Byte = 1
    }
}

fun defaultRosenTimingConstants(): Map<String, ConstValue> = mapOf(
    "SOURCE_DISPUTE_OPEN_DELAY" to ConstValue.LongNum(120),
    "SOURCE_TIMEOUT" to ConstValue.LongNum(360),
    "SERVICE_TIMEOUT" to ConstValue.LongNum(180),
    "VOTING_PERIOD" to ConstValue.LongNum(180),
    "REPORT_MAX_AGE" to ConstValue.LongNum(30),
    "DISPUTE_BURN_DELAY" to ConstValue.LongNum(788_400),
    "WITHDRAWAL_DELAY" to ConstValue.Raw("5040L"),
    "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720),
)
