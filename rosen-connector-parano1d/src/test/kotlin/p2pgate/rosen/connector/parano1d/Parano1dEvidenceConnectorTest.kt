package p2pgate.rosen.connector.parano1d

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.AttestOutcome
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.ChainEvent
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.Evaluation
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.evidence.JsonRpcException
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.testing.AcceptingSigner
import p2pgate.rosen.evidence.testing.RecordingRejectingSigner
import p2pgate.rosen.evidence.testing.conformanceIndexer
import p2pgate.rosen.evidence.testing.conformanceTerms
import p2pgate.rosen.evidence.testing.evidenceRequest
import p2pgate.rosen.evidence.testing.watchRequest
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.toHex

class Parano1dEvidenceConnectorTest {
    private val address = "o1recipient"
    private val owner = "11".repeat(32)
    private val txid = "ab".repeat(32)
    private val proof = "aabb"

    @Test
    fun `valid receipt waits for eighteen blocks signs digest and detects reorg`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        assertTrue(connector.register(watchRequest(fixture.terms, address)) is RegisterResult.Registered)
        fixture.rpc.head = 116
        assertEquals(AttestOutcome.Pending(17, 18), connector.attest(evidenceRequest(fixture.terms, EventLocator(txid)).copy(proof = proof)))
        fixture.rpc.head = 117
        val accepted = connector.attest(evidenceRequest(fixture.terms, EventLocator(txid)).copy(proof = proof)) as AttestOutcome.Accepted
        val expected = ChainEvent.eventId(ChainEvent.eventBytes(
            "parano1d", 8, "mainnet", fixture.commitment, ByteArray(32), fixture.terms.dealId,
            100_000uL, EventLocator(txid), 100uL,
        ))
        assertEquals(expected.toHex(), accepted.stamp.eventDigest)
        assertTrue(connector.isCurrent(accepted.stamp))
        fixture.rpc.blocks.remove(100)
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `malformed and oversized receipts are rejected before RPC`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        connector.register(watchRequest(fixture.terms, address))
        val request = evidenceRequest(fixture.terms, EventLocator(txid))
        assertEquals("proof_required", (connector.attest(request) as AttestOutcome.Rejected).reason)
        assertEquals("bad_proof", (connector.attest(request.copy(proof = "abc")) as AttestOutcome.Rejected).reason)
        assertEquals("bad_proof", (connector.attest(request.copy(proof = "zz")) as AttestOutcome.Rejected).reason)
        assertEquals("oversized_proof", (connector.attest(request.copy(proof = "aa".repeat(128 * 1024 + 1))) as AttestOutcome.Rejected).reason)
        assertEquals(0, fixture.rpc.verifyCalls)
        assertEquals("wrong_event_index", (connector.attest(request.copy(locator = EventLocator(txid, 1), proof = proof)) as AttestOutcome.Rejected).reason)
        assertEquals(0, fixture.rpc.verifyCalls)
    }

    @Test
    fun `receipt authenticity summary and exact output rules are enforced`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        connector.register(watchRequest(fixture.terms, address))
        val request = evidenceRequest(fixture.terms, EventLocator(txid)).copy(proof = proof)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(merkleValid = false)
        assertEquals("invalid_merkle", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(merkleValid = true, canonical = false)
        assertEquals("noncanonical_receipt", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(canonical = true, confirmed = false)
        assertEquals("unconfirmed_receipt", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(confirmed = true, summary = null)
        assertEquals("missing_summary", (connector.attest(request) as AttestOutcome.Rejected).reason)
        val summary = fixture.rpc.validSummary
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary.copy(transactionId = "cd".repeat(32)))
        assertEquals("wrong_txid", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary.copy(outputs = listOf(Parano1dOutput("o1other", 100_000uL))))
        assertEquals("wrong_recipient", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary.copy(outputs = listOf(Parano1dOutput(address, 100_000uL), Parano1dOutput(address, 100_000uL))))
        assertEquals("duplicate_recipient", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary.copy(outputs = listOf(Parano1dOutput(address, 99_999uL))))
        assertEquals("wrong_amount", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary.copy(outputs = listOf(Parano1dOutput(address, 100_001uL))))
        assertEquals("wrong_amount", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.receipt = fixture.rpc.receipt.copy(summary = summary)
        fixture.rpc.blocks.clear()
        assertEquals("header_unavailable", (connector.attest(request) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `stronger caller threshold and locator replay are preserved`() = runTest {
        val first = fixture()
        val store = InMemoryEvidenceWatchStore()
        val connector = first.connector(store = store)
        connector.register(watchRequest(first.terms, address).copy(minConfirmations = 20))
        first.rpc.head = 117
        assertEquals(AttestOutcome.Pending(18, 20), connector.attest(evidenceRequest(first.terms, EventLocator(txid)).copy(proof = proof)))
        first.rpc.head = 119
        assertTrue(connector.attest(evidenceRequest(first.terms, EventLocator(txid)).copy(proof = proof)) is AttestOutcome.Accepted)

        val second = fixture(nonce = 1)
        second.rpc.head = 119
        val other = second.connector(store = store)
        other.register(watchRequest(second.terms, address))
        assertEquals("replay", (other.attest(evidenceRequest(second.terms, EventLocator(txid)).copy(proof = proof)) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `RPC address and health failures are explicit and do not sign`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        assertEquals("address", (connector.register(watchRequest(fixture.terms, "o1unknown")) as RegisterResult.Invalid).field)
        assertEquals("address", (connector.register(watchRequest(fixture.terms, "o1alias")) as RegisterResult.Invalid).field)
        connector.register(watchRequest(fixture.terms, address))
        val request = evidenceRequest(fixture.terms, EventLocator(txid)).copy(proof = proof)
        fixture.rpc.verifyError = JsonRpcException("invalid receipt")
        assertEquals("invalid_receipt", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.verifyError = null
        fixture.rpc.addressEnabled = false
        assertEquals("address", (connector.attest(request) as AttestOutcome.Rejected).reason)
        fixture.rpc.addressEnabled = true
        fixture.rpc.failHead = true
        assertTrue(!connector.health().components.getValue("parano1d"))
    }

    @Test
    fun `read only collection persists receipt evidence without calling signer`() = runTest {
        val fixture = fixture()
        val signer = RecordingRejectingSigner()
        val store = InMemoryEvidenceWatchStore()
        val connector = fixture.connector(store = store, signer = signer)
        connector.register(watchRequest(fixture.terms, address))
        fixture.rpc.head = 117
        val collected = connector.collect(evidenceRequest(fixture.terms, EventLocator(txid)).copy(proof = proof))
        assertTrue(collected is Evaluation.Accepted)
        assertEquals(0, signer.calls)
        assertEquals(EvidenceWatchStatus.SIGNED, store.find("parano1d", fixture.terms.dealId.toHex(), 0)?.status)
        val stamp = PaymentStamp(
            "04".repeat(32), "03".repeat(32), fixture.terms.dealId.toHex(), 0,
            collected.eventDigest.toHex(), "1000", 0, "00".repeat(65),
        )
        assertTrue(connector.isCurrent(stamp))
        assertEquals(0, signer.calls)
    }

    private fun fixture(nonce: Long = 0): Fixture {
        val commitment = ChainRecipient.commitment("parano1d", 8, 1, ByteArray(32) { 1 }, nonce, owner.hexToBytes(), 100_000)
        val base = conformanceTerms(8, commitment)
        val terms = if (nonce == 0L) base else RosenDealTerms(
            base.vaultId, nonce, base.sourceChain, base.sourceAsset, base.sourceAddress, commitment, base.backupRecipientHash,
            base.sourceAmount, base.destinationChain, base.destinationAsset, commitment, base.minimumReceiveAmount, base.signedAt,
            base.sourcePoolId, base.destinationPoolId, base.payoutAmount, base.maxDisputeNanoErg,
        )
        return Fixture(terms, commitment, FakeParano1dRpc(address, owner, txid))
    }

    private data class Fixture(val terms: RosenDealTerms, val commitment: ByteArray, val rpc: FakeParano1dRpc) {
        fun connector(
            store: InMemoryEvidenceWatchStore = InMemoryEvidenceWatchStore(),
            signer: RosenPaymentSigner = AcceptingSigner(),
        ) = Parano1dEvidenceConnector(8, "mainnet", conformanceIndexer(terms), store, signer, 18, rpc)
    }
}

internal class FakeParano1dRpc(
    private val address: String,
    ownerHex: String,
    txid: String,
) : Parano1dEvidenceRpc {
    private val owner = ownerHex.hexToBytes()
    val validSummary = Parano1dReceiptSummary(txid, 100, listOf(Parano1dOutput(address, 100_000uL)))
    var receipt = Parano1dReceipt(true, true, true, validSummary)
    var head = 100L
    var verifyCalls = 0
    var verifyError: JsonRpcException? = null
    var addressEnabled = true
    var failHead = false
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))

    override suspend fun validateAddress(address: String): Parano1dAddress? =
        if (addressEnabled && (address == this.address || address == "o1alias")) Parano1dAddress(this.address, owner) else null

    override suspend fun verifyReceipt(receiptHex: String): Parano1dReceipt {
        verifyCalls++
        verifyError?.let { throw it }
        return receipt
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = if (failHead) throw java.io.IOException("RPC unavailable") else head
}
