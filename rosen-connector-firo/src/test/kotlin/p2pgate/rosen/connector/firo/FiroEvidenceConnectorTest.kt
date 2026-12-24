package p2pgate.rosen.connector.firo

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

class FiroEvidenceConnectorTest {
    private val address = "firo-transparent-address"
    private val script = "76a914000000000000000000000000000000000000000088ac"
    private val txid = "ab".repeat(32)

    @Test
    fun `valid transparent output signs exact digest and reorg invalidates it`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        assertTrue(connector.register(watchRequest(fixture.terms, address)) is RegisterResult.Registered)
        fixture.rpc.head = 101
        val accepted = connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Accepted
        val expected = ChainEvent.eventId(ChainEvent.eventBytes(
            "firo", 7, "mainnet", fixture.commitment, ByteArray(32), fixture.terms.dealId,
            100_000uL, EventLocator(txid, 1), 100uL,
        ))
        assertEquals(expected.toHex(), accepted.stamp.eventDigest)
        assertEquals("already_signed", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        fixture.rpc.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `wrong output fields and Spark addresses are rejected without signing`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        assertEquals("address", (connector.register(watchRequest(fixture.terms, "spark-address")) as RegisterResult.Invalid).field)
        connector.register(watchRequest(fixture.terms, address))
        fixture.rpc.tx = fixture.rpc.tx.copy(outputs = fixture.rpc.tx.outputs.map { if (it.index == 1L) it.copy(amountSatoshis = 99_999uL) else it })
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        fixture.rpc.tx = fixture.rpc.tx.copy(outputs = fixture.rpc.tx.outputs.map { if (it.index == 1L) it.copy(amountSatoshis = 100_001uL) else it })
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        fixture.rpc.tx = fixture.rpc.tx.copy(outputs = fixture.rpc.tx.outputs.map { if (it.index == 1L) it.copy(amountSatoshis = 100_000uL, scriptPubKey = "00") else it })
        assertEquals("wrong_recipient", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        assertEquals("wrong_vout", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 2))) as AttestOutcome.Rejected).reason)
        fixture.rpc.tx = fixture.rpc.tx.copy(transactionId = "cd".repeat(32))
        assertEquals("wrong_txid", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        fixture.rpc.tx = fixture.rpc.tx.copy(transactionId = txid, outputs = listOf(FiroOutput(1, script, 100_000uL)))
        fixture.rpc.rejectAddress = true
        assertEquals("address", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `confirmation boundary is enforced and a later ChainLock finalizes payment`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector(defaultConfirmations = 2)
        connector.register(watchRequest(fixture.terms, address).copy(minConfirmations = 2))
        assertEquals(AttestOutcome.Pending(0, 2), connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))))
        fixture.rpc.tx = fixture.rpc.tx.copy(chainLock = true)
        val accepted = connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Accepted
        assertTrue(connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `ChainLock can replace an unmet confirmation threshold and later appears on block`() = runTest {
        val fixture = fixture()
        fixture.rpc.tx = fixture.rpc.tx.copy(chainLock = true)
        val connector = fixture.connector(defaultConfirmations = 10)
        connector.register(watchRequest(fixture.terms, address).copy(minConfirmations = 10))
        val accepted = connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Accepted
        assertTrue(connector.isCurrent(accepted.stamp))
        fixture.rpc.tx = fixture.rpc.tx.copy(chainLock = false)
        fixture.rpc.chainLocks += "block-100"
        assertTrue(connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `locator cannot be replayed for another deal`() = runTest {
        val first = fixture()
        val store = InMemoryEvidenceWatchStore()
        val connector = first.connector(store = store)
        connector.register(watchRequest(first.terms, address))
        first.rpc.head = 101
        connector.attest(evidenceRequest(first.terms, EventLocator(txid, 1)))
        val second = fixture(nonce = 1)
        val other = second.connector(store = store)
        other.register(watchRequest(second.terms, address))
        assertEquals("replay", (other.attest(evidenceRequest(second.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
    }

    @Test
    fun `missing noncanonical and unhealthy RPC states do not produce signatures`() = runTest {
        val fixture = fixture()
        val connector = fixture.connector()
        connector.register(watchRequest(fixture.terms, address))
        fixture.rpc.notFound = true
        assertEquals("tx_not_found", (connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))) as AttestOutcome.Rejected).reason)
        fixture.rpc.notFound = false
        fixture.rpc.tx = fixture.rpc.tx.copy(blockHeight = null, blockHash = "orphan")
        assertEquals(AttestOutcome.Pending(0, 1), connector.attest(evidenceRequest(fixture.terms, EventLocator(txid, 1))))
        fixture.rpc.failHead = true
        assertTrue(!connector.health().components.getValue("firo"))
    }

    @Test
    fun `read only collection persists evidence without calling signer`() = runTest {
        val fixture = fixture()
        val signer = RecordingRejectingSigner()
        val store = InMemoryEvidenceWatchStore()
        val connector = fixture.connector(store = store, signer = signer)
        connector.register(watchRequest(fixture.terms, address))
        fixture.rpc.head = 101
        val collected = connector.collect(evidenceRequest(fixture.terms, EventLocator(txid, 1)))
        assertTrue(collected is Evaluation.Accepted)
        assertEquals(0, signer.calls)
        val watch = store.find("firo", fixture.terms.dealId.toHex(), 0)
        assertEquals(EvidenceWatchStatus.SIGNED, watch?.status)
        val stamp = PaymentStamp(
            "04".repeat(32), "03".repeat(32), fixture.terms.dealId.toHex(), 0,
            collected.eventDigest.toHex(), "1000", 0, "00".repeat(65),
        )
        assertTrue(connector.isCurrent(stamp))
        assertEquals(0, signer.calls)
    }

    private fun fixture(nonce: Long = 0): Fixture {
        val commitment = ChainRecipient.commitment("firo", 7, 1, ByteArray(32) { 1 }, nonce, script.hexToBytes(), 100_000)
        val base = conformanceTerms(7, commitment)
        val terms = if (nonce == 0L) base else RosenDealTerms(
            base.vaultId, nonce, base.sourceChain, base.sourceAsset, base.sourceAddress, commitment, base.backupRecipientHash,
            base.sourceAmount, base.destinationChain, base.destinationAsset, commitment, base.minimumReceiveAmount, base.signedAt,
            base.sourcePoolId, base.destinationPoolId, base.payoutAmount, base.maxDisputeNanoErg,
        )
        return Fixture(terms, commitment, FakeFiroRpc(address to script, txid))
    }

    private data class Fixture(val terms: p2pgate.rosen.offchain.RosenDealTerms, val commitment: ByteArray, val rpc: FakeFiroRpc) {
        fun connector(
            defaultConfirmations: Int = 1,
            store: InMemoryEvidenceWatchStore = InMemoryEvidenceWatchStore(),
            signer: RosenPaymentSigner = AcceptingSigner(),
        ) = FiroEvidenceConnector(7, "mainnet", conformanceIndexer(terms), store, signer, defaultConfirmations, rpc)
    }
}

internal class FakeFiroRpc(addressScript: Pair<String, String>, txid: String) : FiroEvidenceRpc {
    private val address = addressScript.first
    private val script = addressScript.second
    var head = 100L
    var tx = FiroTransaction(
        txid,
        listOf(FiroOutput(0, "00", 100_000uL), FiroOutput(1, script, 100_000uL)),
        100,
        "block-100",
        false,
    )
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))
    val chainLocks = mutableSetOf<String>()
    var notFound = false
    var rejectAddress = false
    var failHead = false

    override suspend fun validateAddress(address: String): String? = if (!rejectAddress && address == this.address) script else null
    override suspend fun transaction(txid: String): FiroTransaction? = if (notFound) null else tx
    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = if (failHead) throw java.io.IOException("RPC unavailable") else head
    override suspend fun chainLocked(height: Long, hash: String): Boolean =
        hash in chainLocks || (tx.chainLock && hash == tx.blockHash && height == tx.blockHeight)
}
