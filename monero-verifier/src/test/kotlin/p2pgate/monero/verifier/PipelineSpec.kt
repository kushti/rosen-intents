package p2pgate.monero.verifier

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The §7.1 unit matrix against mocked daemon/wallet RPC: check order and
 * rejection codes per `phase-1-monero-oracle.md` §4.3, registration per §5.2.
 */
class PipelineSpec {

    private val txid = "9e".repeat(32)
    private val proof = "InV2ProofStringForTestsOnly"

    /** A daemon carrying [txid] at [inclusionHeight] with canonical block hash [blockHash]. */
    private fun FakeDaemonRpc.withTx(
        txid: String,
        inclusionHeight: Long,
        blockHash: String = "ef".repeat(32),
        inPool: Boolean = false,
    ) {
        txs[txid] = DaemonTx(txHash = txid, blockHeight = if (inPool) null else inclusionHeight, inPool = inPool)
        headers[inclusionHeight] = DaemonBlockHeader(inclusionHeight, blockHash)
    }

    @Test
    fun `7_1_1 valid proof reaches READY with all fields echoed, then posts on retry`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        h.daemon.withTx(txid, inclusionHeight = 1_990)
        h.chain.failBroadcast = true // keep the entry observable at READY (§4.5: retryable)

        val first = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(first)
        assertEquals("broadcast_failed", first.reason)
        val ready = h.store.find(dealId)!!
        assertEquals(WatchStatus.READY, ready.status)
        assertEquals(txid, ready.txid)
        assertEquals(proof, ready.proof)
        assertEquals(1_990L, ready.inclusionHeight)
        assertEquals("ef".repeat(32), ready.inclusionBlockHash)

        // Broadcast recovers: the retry posts without re-running the Monero checks.
        h.chain.failBroadcast = false
        val second = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Posted>(second)
        val posted = h.store.find(dealId)!!
        assertEquals(WatchStatus.POSTED, posted.status)
        assertEquals(second.boxId, posted.attestationBoxId)
    }

    @Test
    fun `7_1_2 a non-Good check_tx_proof is bad_proof`() = runBlocking {
        val h = PipelineHarness(walletResult = TxProofResult(good = false, inPool = false, received = 0uL))
        val dealId = h.registerValid()
        h.daemon.withTx(txid, 1_990)
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("bad_proof", outcome.reason)
        assertEquals(400, outcome.httpStatus)
        assertEquals(WatchStatus.WATCHING, h.store.find(dealId)!!.status)
    }

    @Test
    fun `7_1_3 a tx the daemon does not know is tx_not_found`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("tx_not_found", outcome.reason)
    }

    @Test
    fun `7_1_4 a received amount other than amountPiconero is wrong_amount`() = runBlocking {
        val h = PipelineHarness(walletResult = TxProofResult(good = true, inPool = false, received = 999_999_999_999uL))
        val dealId = h.registerValid()
        h.daemon.withTx(txid, 1_990)
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("wrong_amount", outcome.reason)
        assertEquals(WatchStatus.REJECTED, h.store.find(dealId)!!.status)
    }

    @Test
    fun `7_1_5 below N confirmations is a 202 unconfirmed with counts, then posts once deep enough`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        h.daemon.withTx(txid, inclusionHeight = 1_995) // height 2000 → 5 confirmations

        val pending = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Pending>(pending)
        assertEquals(5L, pending.confirmations)
        assertEquals(10, pending.required)
        assertEquals(WatchStatus.CONFIRMING, h.store.find(dealId)!!.status)

        h.daemon.height = 2_006 // 11 confirmations
        val done = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Posted>(done)
        assertEquals(WatchStatus.POSTED, h.store.find(dealId)!!.status)
    }

    @Test
    fun `7_1_6a registration with a mismatched recipientHash is 422`() {
        val h = PipelineHarness()
        val terms = TestSupport.makeTerms(TestSupport.MAINNET_1) // hash binds MAINNET_1
        val result = h.pipeline.register(
            terms.encode().toHex(), TestSupport.MAINNET_2, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, null,
        )
        assertIs<Pipeline.RegisterResult.Invalid>(result)
        assertEquals("recipientHash", result.field)
    }

    @Test
    fun `7_1_6b registration with an integrated address is 422`() {
        val h = PipelineHarness()
        val terms = TestSupport.makeTerms(TestSupport.MAINNET_1)
        val result = h.pipeline.register(
            terms.encode().toHex(), TestSupport.MAINNET_INTEGRATED, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, null,
        )
        assertIs<Pipeline.RegisterResult.Invalid>(result)
        assertEquals("address", result.field)
    }

    @Test
    fun `7_1_6c registration with a wrong-network address is 422`() {
        val h = PipelineHarness()
        val terms = TestSupport.makeTerms(TestSupport.MAINNET_1)
        val result = h.pipeline.register(
            terms.encode().toHex(), TestSupport.TESTNET_1, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, null,
        )
        assertIs<Pipeline.RegisterResult.Invalid>(result)
        assertEquals("address", result.field)
    }

    @Test
    fun `7_1_6d registration with an amount mismatch against the deal terms is 422`() {
        val h = PipelineHarness()
        val terms = TestSupport.makeTerms(TestSupport.MAINNET_1)
        val result = h.pipeline.register(
            terms.encode().toHex(), TestSupport.MAINNET_1, (terms.amount + 1uL).toString(), TestSupport.QUOTE_EXPIRY, null,
        )
        assertIs<Pipeline.RegisterResult.Invalid>(result)
        assertEquals("amountPiconero", result.field)
    }

    @Test
    fun `7_1_7 re-registering the same fields is idempotent, different fields are 409`() {
        val h = PipelineHarness()
        val terms = TestSupport.makeTerms(TestSupport.MAINNET_1)
        val first = h.pipeline.register(terms.encode().toHex(), TestSupport.MAINNET_1, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, 20)
        assertIs<Pipeline.RegisterResult.Registered>(first)
        val again = h.pipeline.register(terms.encode().toHex(), TestSupport.MAINNET_1, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, 20)
        assertIs<Pipeline.RegisterResult.Registered>(again)
        assertEquals(first.dealId, again.dealId)
        assertEquals(20, h.store.find(first.dealId)!!.minConfirmations)

        val changed = h.pipeline.register(terms.encode().toHex(), TestSupport.MAINNET_1, terms.amount.toString(), TestSupport.QUOTE_EXPIRY, 10)
        assertIs<Pipeline.RegisterResult.Conflict>(changed)
    }

    @Test
    fun `7_1_8 the same txid under a second dealId is replay`() = runBlocking {
        val h = PipelineHarness()
        val deal1 = h.registerValid(address = TestSupport.MAINNET_1, nonce = ByteArray(16) { it.toByte() })
        h.daemon.withTx(txid, inclusionHeight = 1_995) // below N: parks CONFIRMING, attaches the txid
        assertIs<Pipeline.AttestOutcome.Pending>(h.pipeline.attest(deal1, txid, proof))

        val deal2 = h.registerValid(address = TestSupport.MAINNET_2, nonce = ByteArray(16) { (it + 1).toByte() })
        val outcome = h.pipeline.attest(deal2, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("replay", outcome.reason)
        assertEquals(409, outcome.httpStatus)
        assertNull(h.store.find(deal2)!!.txid)
    }

    @Test
    fun `7_1_10 an expired watch entry is rejected as expired`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid(expiresAt = TestSupport.NOW_MS / 1000 + 5)
        h.daemon.withTx(txid, 1_990)
        h.clock.addAndGet(10_000) // now past expiresAt
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("expired", outcome.reason)
        assertEquals(WatchStatus.EXPIRED, h.store.find(dealId)!!.status)
    }

    @Test
    fun `7_1_11 a 2^63 amount parses and compares as unsigned`() = runBlocking {
        val big = 9_223_372_036_854_775_808uL // 2^63, above Long.MAX_VALUE
        val h = PipelineHarness(walletResult = TxProofResult(good = true, inPool = false, received = big))
        val dealId = h.registerValid(amount = big)
        h.daemon.withTx(txid, 1_990)
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Posted>(outcome)
        assertEquals(big, h.store.find(dealId)!!.amountPiconero)
    }

    @Test
    fun `attestation for an unknown dealId is unknown_deal`() = runBlocking {
        val h = PipelineHarness()
        val outcome = h.pipeline.attest("00".repeat(32), txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("unknown_deal", outcome.reason)
        assertEquals(404, outcome.httpStatus)
    }

    @Test
    fun `a daemon hash mismatch is height_mismatch`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        h.daemon.txs[txid] = DaemonTx(txHash = "ff".repeat(32), blockHeight = 1_990, inPool = false)
        val outcome = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("height_mismatch", outcome.reason)
    }

    @Test
    fun `a POSTED deal cannot attest again (replay)`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        h.daemon.withTx(txid, 1_990)
        assertIs<Pipeline.AttestOutcome.Posted>(h.pipeline.attest(dealId, txid, proof))
        h.poster.sweep() // pretend confirmation settled; the never-twice rule must still hold
        // The chain now shows the attestation live.
        h.chain.oracleBox = TestSupport.oracleChainBox(r4 = hexToBytes(dealId))
        h.poster.sweep()
        val again = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(again)
        assertEquals("replay", again.reason)
    }

    @Test
    fun `a second deal attesting while one is in flight is 409 in_flight`() = runBlocking {
        val h = PipelineHarness()
        val deal1 = h.registerValid(address = TestSupport.MAINNET_1, nonce = ByteArray(16) { it.toByte() })
        h.daemon.withTx(txid, 1_990)
        assertIs<Pipeline.AttestOutcome.Posted>(h.pipeline.attest(deal1, txid, proof))
        assertTrue(h.poster.isInFlight())

        val deal2 = h.registerValid(address = TestSupport.MAINNET_2, nonce = ByteArray(16) { (it + 1).toByte() })
        val txid2 = "7d".repeat(32)
        h.daemon.withTx(txid2, 1_990)
        val outcome = h.pipeline.attest(deal2, txid2, proof)
        assertIs<Pipeline.AttestOutcome.Rejected>(outcome)
        assertEquals("in_flight", outcome.reason)
        assertEquals(409, outcome.httpStatus)
    }
}
