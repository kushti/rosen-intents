package p2pgate.contracts

import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigmastate.crypto.DLogProtocol
import sigmastate.crypto.SigmaProtocolPrivateInput
import scala.Tuple2

private fun <A, B> t(a: A, b: B): Tuple2<A, B> = Tuple2.apply(a, b)

/**
 * Test fixture for the vendored `oracle.es`: a fresh oracle keypair, the
 * compiled oracle tree, the oracle singleton box, and the prove/verify
 * driver. (Trimmed from the earlier `VaultFixture` port on 2026-10-25 when
 * the p2p vault contracts were removed from this repo — they are not needed
 * for the Monero oracle.)
 *
 * The NFT id derives from the fixture's random oracle key (salted by
 * [idSalt]), so two fixture instances are two independent oracle deployments.
 */
class OracleFixture(
    idSalt: Byte = 0,
) {

    // --- keys (compressed secp256k1 points go into the script constants) ---
    val oracleKey: DLogProtocol.DLogProverInput = SigmaBridge.dlogRandom()

    /** A second random key, for the wrong-key tests. */
    val otherKey: DLogProtocol.DLogProverInput = SigmaBridge.dlogRandom()

    val oraclePk: ByteArray = SigmaBridge.ecpEncoded(SigmaBridge.ecp(oracleKey), true)

    // --- token identifiers (derived from this fixture's keys) ---
    val oracleNftId: ByteArray = SigmaBridge.blake2b256(byteArrayOf(idSalt, 1), oraclePk)

    val boxValue: Long = 1_000_000L // nanoERG

    // --- heights ---
    val creationHeight: Int = 1000

    // --- compiled contract ---
    val oracleTree: ErgoTree = ContractCompiler.compileResource(
        "oracle.es",
        mapOf(
            "ORACLE_NFT_ID" to ConstValue.Bytes(oracleNftId),
            "ORACLE_KEY" to ConstValue.Bytes(oraclePk),
        ),
    )

    // --- boxes ---

    private fun tok(id: ByteArray, amount: Long) = t(id, amount)

    private fun tokens(vararg toks: Tuple2<ByteArray, Long>) =
        SigmaBridge.tokens(toks.toList())

    val oracleBox: ErgoBox = SigmaBridge.box(
        boxValue, oracleTree, tokens(tok(oracleNftId, 1L)), SigmaBridge.emptyRegs(),
        "cd".repeat(32), 0, creationHeight,
    )

    // --- outputs ---

    /** Rotation target for the oracle box: same script, NFT preserved. */
    fun oracleOut(value: Long = boxValue, amount: Long = 1L): ErgoBoxCandidate =
        SigmaBridge.candidate(value, oracleTree, creationHeight, tokens(tok(oracleNftId, amount)), SigmaBridge.emptyRegs())

    // --- prove/verify driver ---

    /** Runs the full prover/interpreter roundtrip for a spend of [selfBox]; returns acceptance. */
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
        val miner = SigmaBridge.groupElement(SigmaBridge.ecp(oracleKey))
        val preHeader = TestPreHeader(timestampMs, height, miner)
        val ctx = SigmaBridge.contextWithPreHeader(
            preHeader,
            SigmaBridge.indexedSeq(inputs), SigmaBridge.indexedSeq(dataInputs),
            tx, 0, SigmaBridge.contextExtension(vars), ACTIVATED_VERSION,
        )
        val msg = tx.messageToSign()
        // A spend whose script throws during reduction (e.g. a missing context
        // variable) is simply rejected, not an error here.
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
