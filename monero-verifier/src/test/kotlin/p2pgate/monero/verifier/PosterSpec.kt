package p2pgate.monero.verifier

import org.ergoplatform.ErgoBox
import org.ergoplatform.appkit.impl.SignedTransactionImpl
import org.junit.jupiter.api.Test
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import p2pgate.contracts.TestPreHeader
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * §7.2.1–7.2.4: the poster against a mocked Ergo chain. 7.2.1 prover-verifies
 * the built transaction against the vendored `oracle.es` (compiled once here,
 * for verification only — the verifier itself never compiles scripts).
 */
class PosterSpec {

    private val dealId = ByteArray(32) { (it * 17 + 5).toByte() }
    private val otherDealId = ByteArray(32) { (it * 19 + 3).toByte() }

    private fun newPoster(chain: FakeErgoChain, log: RecordingEventLog = RecordingEventLog()): Poster =
        Poster(TestSupport.oracleTreeHex, TestSupport.oracleNftHex, chain, TestSupport.ORACLE_SECRET, log)

    @Test
    fun `7_2_1 OUTPUTS(0) preserves tree, NFT and carries R4 == dealId, prover-verified against oracle_es`() {
        val chain = FakeErgoChain(TestSupport.oracleChainBox(), TestSupport.fundingBox())
        val poster = newPoster(chain)
        val result = poster.post(dealId)
        assertIs<Poster.Posted>(result)

        // The vendored script compiled with this (key, NFT) pair is the config tree.
        val oracleTree = ContractCompiler.compileResource(
            "oracle.es",
            mapOf(
                "ORACLE_NFT_ID" to ConstValue.Bytes(TestSupport.ORACLE_NFT_ID),
                "ORACLE_KEY" to ConstValue.Bytes(TestSupport.publicKey(TestSupport.ORACLE_SECRET)),
            ),
        )
        assertEquals(oracleTree.bytes().toHex(), TestSupport.oracleTreeHex)

        // OUTPUTS(0) shape: same proposition bytes, NFT id and amount preserved, R4 == dealId.
        val out0 = result.signedTx.outputsToSpend[0]
        assertEquals(result.boxId, out0.id.toString())
        assertTrue(out0.ergoTree.bytes().contentEquals(oracleTree.bytes()))
        assertEquals(TestSupport.oracleNftHex, out0.tokens[0].id.toString())
        assertEquals(1L, out0.tokens[0].value)
        val r4 = out0.registers.single { it.value is sigma.Coll<*> }.value as sigma.Coll<*>
        assertTrue(dealId.contentEquals(r4.toArray() as ByteArray))

        // Prover-verify the signed spend against the compiled oracle.es: the
        // oracle input's proof must verify over the real unsigned message.
        val signedTx = (result.signedTx as SignedTransactionImpl).tx
        val oracleInput = TestSupport.oracleChainBox().toErgoBox()
        val feeInput = TestSupport.fundingBox().toErgoBox()
        val miner = SigmaBridge.groupElement(SigmaBridge.ecp(SigmaBridge.dlogRandom()))
        val ctx = SigmaBridge.contextWithPreHeader(
            TestPreHeader(TestSupport.NOW_MS, chain.currentHeight(), miner),
            SigmaBridge.indexedSeq(listOf(oracleInput, feeInput)),
            SigmaBridge.indexedSeq(emptyList<ErgoBox>()),
            signedTx,
            0,
            SigmaBridge.contextExtension(emptyMap()),
            1,
        )
        val proof = signedTx.inputs().apply(0).spendingProof()
        assertTrue(SigmaBridge.verify(oracleTree, ctx, proof, signedTx.messageToSign()))
    }

    @Test
    fun `7_2_2 one attestation in flight — a second post while unconfirmed is rejected`() {
        val chain = FakeErgoChain(TestSupport.oracleChainBox(), TestSupport.fundingBox())
        val poster = newPoster(chain)
        assertIs<Poster.Posted>(poster.post(dealId))
        assertTrue(poster.isInFlight())
        assertIs<Poster.InFlight>(poster.post(otherDealId))
        assertEquals(1, chain.broadcasted.size)
    }

    @Test
    fun `7_2_3 never twice per dealId — not after confirmation, not after a restart`() {
        val chain = FakeErgoChain(TestSupport.oracleChainBox(), TestSupport.fundingBox())
        val poster = newPoster(chain)
        val posted = poster.post(dealId)
        assertIs<Poster.Posted>(posted)

        // The new box confirms on chain: the in-flight marker clears.
        chain.oracleBox = TestSupport.oracleChainBox(r4 = dealId).let {
            ErgoBoxData(posted.boxId, it.transactionId, it.index, it.value, it.creationHeight, it.ergoTreeHex, it.tokens, it.registers)
        }
        poster.sweep()
        assertTrue(!poster.isInFlight())
        assertIs<Poster.AlreadyPosted>(poster.post(dealId))

        // A restarted poster (local memory lost) is stopped by the chain check.
        val restarted = newPoster(chain)
        assertIs<Poster.AlreadyPosted>(restarted.post(dealId))
        assertEquals(1, chain.broadcasted.size)
    }

    @Test
    fun `7_2_4 broadcast failure leaves nothing marked and the next attempt retries`() {
        val chain = FakeErgoChain(TestSupport.oracleChainBox(), TestSupport.fundingBox())
        val poster = newPoster(chain)
        chain.failBroadcast = true
        assertIs<Poster.BroadcastFailed>(poster.post(dealId))
        assertTrue(chain.broadcasted.isEmpty())
        assertTrue(!poster.isInFlight())

        chain.failBroadcast = false
        assertIs<Poster.Posted>(poster.post(dealId))
    }

    @Test
    fun `an on-chain box with the wrong tree or without the NFT is refused before signing`() {
        val chain = FakeErgoChain(
            TestSupport.oracleChainBox().let {
                ErgoBoxData(it.boxId, it.transactionId, it.index, it.value, it.creationHeight,
                    TestSupport.oracleP2pkTreeHex, it.tokens, it.registers)
            },
            TestSupport.fundingBox(),
        )
        val poster = newPoster(chain)
        org.junit.jupiter.api.assertThrows<IllegalStateException> { poster.post(dealId) }
        assertTrue(chain.broadcasted.isEmpty())
    }
}
