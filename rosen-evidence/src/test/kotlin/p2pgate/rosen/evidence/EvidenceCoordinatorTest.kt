package p2pgate.rosen.evidence

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.testing.conformanceTerms
import p2pgate.rosen.evidence.testing.evidenceRequest
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.nostr.PaymentStamp

class EvidenceCoordinatorTest {
    @Test
    fun `registry routes source and destination and checks connector health`() = runTest {
        val source = FakeConnector("bitcoin", 3)
        val destination = FakeConnector("tron", 5)
        val coordinator = EvidenceCoordinator(listOf(source, destination), InMemoryEvidenceWatchStore(), 1_000_000)
        val terms = conformanceTerms(3, ByteArray(32) { 1 })
        val destinationTerms = conformanceTerms(5, ByteArray(32) { 1 })
        val watch = WatchRequest(terms.encode(), "address", 0, 1000, 1, 100)
        assertTrue(coordinator.register(watch) is RegisterResult.Registered)
        assertEquals(1, source.registrations)
        assertEquals(0, destination.registrations)
        assertTrue(coordinator.health().containsKey("tron"))
        assertFailsWith<IllegalArgumentException> { EvidenceConnectorRegistry(listOf(source, FakeConnector("bitcoin", 3))) }
        assertFailsWith<IllegalArgumentException> { EvidenceConnectorRegistry(listOf(source, FakeConnector("tron", 3))) }
        assertTrue(destinationTerms.sourceChain != terms.sourceChain)
    }
    @Test
    fun `coordinator attestation current policy reorg polling and signed watches`() = runTest {
        val connector = FakeConnector("bitcoin", 3)
        val store = InMemoryEvidenceWatchStore()
        val coordinator = EvidenceCoordinator(listOf(connector), store, 1_000_000)
        val terms = conformanceTerms(3, ByteArray(32) { 1 })
        val outcome = coordinator.attest(evidenceRequest(terms, EventLocator("ab".repeat(32))))
        val stamp = (outcome as AttestOutcome.Accepted).stamp
        store.register(EvidenceWatch(
            "bitcoin", terms.dealId.toHex(), terms.encode(), "address", ByteArray(32) { 1 }, ByteArray(32), 0,
            100_000uL, 1000, 1, status = EvidenceWatchStatus.SIGNED, eventDigest = stamp.eventDigest,
        ))
        assertTrue(coordinator.isCurrent(stamp))
        coordinator.requireCurrent(terms.dealId.toHex(), 0, stamp.eventDigest.hexToBytes())
        assertFailsWith<IllegalStateException> { coordinator.requireCurrent(terms.dealId.toHex(), 1, stamp.eventDigest.hexToBytes()) }
        assertEquals(1, coordinator.signedWatches().size)
        coordinator.checkReorgs()
        assertEquals(1, connector.reorgs)
        assertFailsWith<IllegalStateException> { coordinator.requireCurrent("02".repeat(32), 0, ByteArray(32)) }
    }
}

private class FakeConnector(
    override val chainKey: String,
    override val wireChainId: Int,
) : EvidenceConnector {
    var registrations = 0
    var reorgs = 0

    override suspend fun register(request: WatchRequest): RegisterResult {
        registrations++
        return RegisterResult.Registered("01".repeat(32))
    }

    override suspend fun attest(request: EvidenceRequest): AttestOutcome = AttestOutcome.Accepted(
        PaymentStamp("04".repeat(32), "03".repeat(32), request.dealId, request.reportKind, "ab".repeat(32), "1000", 0, "00".repeat(65)),
    )
    override suspend fun collect(request: EvidenceRequest): Evaluation = Evaluation.Accepted(100, "block", "ab".repeat(32).hexToBytes())
    override suspend fun isCurrent(stamp: PaymentStamp): Boolean = true
    override suspend fun checkReorgs() { reorgs++ }
    override suspend fun health(): ConnectorHealth = ConnectorHealth(mapOf(chainKey to true))
}
