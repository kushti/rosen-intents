package p2pgate.rosen.offchain

import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import p2pgate.contracts.TestPreHeader
import p2pgate.contracts.TestProver
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.SigmaProtocolPrivateInput

class OffchainOracleFixture(private val activatedVersion: Byte = 1) {
    private val key = SigmaBridge.dlogRandom()
    val oracleTree: ErgoTree = ContractCompiler.compileResource(
        "oracle.es",
        mapOf(
            "ORACLE_NFT_ID" to ConstValue.Bytes(SigmaBridge.blake2b256(byteArrayOf(1))),
            "ORACLE_KEY" to ConstValue.Bytes(SigmaBridge.ecpEncoded(SigmaBridge.ecp(key), true)),
        ),
    )

    fun verifySpend(
        tree: ErgoTree,
        selfBox: ErgoBox,
        inputs: List<ErgoBox>,
        dataInputs: List<ErgoBox> = emptyList(),
        outputs: List<ErgoBoxCandidate>,
        height: Int,
        vars: Map<Int, EvaluatedValue<out SType>>,
        secrets: List<SigmaProtocolPrivateInput<*>> = emptyList(),
    ): Boolean {
        val ext = SigmaBridge.contextExtension(vars)
        val extIndex = inputs.indexOf(selfBox)
        val tx = SigmaBridge.unsignedTxWithExt(inputs, dataInputs, outputs, ext, extIndex)
        val preHeader = TestPreHeader(1_700_000_000_000L, height, SigmaBridge.groupElement(SigmaBridge.ecp(key)))
        val ctx = SigmaBridge.contextWithPreHeader(
            preHeader,
            SigmaBridge.indexedSeq(inputs), SigmaBridge.indexedSeq(dataInputs), tx, extIndex, ext, activatedVersion,
        )
        val msg = tx.messageToSign()
        val pr0 = try {
            if (secrets.isEmpty()) SigmaBridge.proverResultEmpty() else SigmaBridge.prove(TestProver(secrets), tree, ctx, msg).get()
        } catch (error: Throwable) {
            if (System.getProperty("p2pgate.debug") != null) println("DEBUG prove/reduce failure: ${error.message}")
            return false
        }
        val result = sigma.interpreter.ProverResult(pr0.proof(), ext)
        val ok = SigmaBridge.verify(tree, ctx, result, msg)
        if (!ok && System.getProperty("p2pgate.debug") != null) {
            println("DEBUG verify false: ${SigmaBridge.verifyDetail(tree, ctx, result, msg)}")
        }
        return ok
    }
}
