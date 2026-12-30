package p2pgate.rosen.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import p2pgate.rosen.evidence.ConnectorHealth
import p2pgate.rosen.evidence.EvidenceConnector
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.EvidenceRequest
import p2pgate.rosen.evidence.EvidenceWatch
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.WatchRequest
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp

class ServiceFinalizeDisputeSelectionTest {
    @Test
    fun `finalizeDispute selects open destination dispute when finalized source dispute is tracked`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer(height = 500)
        val dealId = "d1".repeat(32)
        val record = dealRecord(dealId)
        store.putDeal(record)
        val dealBox = RosenBox(
            "deal-d1:0", indexer.manifest.dealScriptHash, 8_000_000, 100,
            listOf(RosenToken("cd".repeat(32), 1)),
            mapOf(
                4 to BytesValue(dealId.hexToBytes()),
                5 to BytesValue(ByteArray(32) { 9 }),
                6 to BytesListValue(listOf(serviceVault.hexToBytes(), serviceSourcePool.hexToBytes(), serviceDestinationPool.hexToBytes(), serviceSourcePool.hexToBytes())),
                7 to LongsValue(listOf(1, 100_000, 100, 1, 600, 1_000_000)),
                8 to BytesListValue(listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })),
            ),
        )
        indexer.deals[dealBox.id] = TrackedDeal(dealBox)
        val digest = "aa".repeat(32)

        val finalizedSource = disputeBox(
            id = "disp-src:0",
            poolId = serviceSourcePool,
            dealId = dealId,
            reportKind = 0L,
            status = 1L,
            createdHeight = 100L,
            deadline = 280L,
            finalizedHeight = 200L,
            paidDigest = digest.hexToBytes(),
        )
        val openDestination = disputeBox(
            id = "disp-dst:0",
            poolId = serviceDestinationPool,
            dealId = dealId,
            reportKind = 1L,
            status = 0L,
            createdHeight = 300L,
            deadline = 480L,
            votes = List(5) { digest.hexToBytes() } + List(3) { ByteArray(0) },
        )
        // Insert finalized source dispute first so iteration order exercises open-dispute filtering.
        indexer.disputes[finalizedSource.id] = TrackedDispute(finalizedSource)
        indexer.disputes[openDestination.id] = TrackedDispute(openDestination)
        val watchStore = InMemoryEvidenceWatchStore()
        registerCurrentPayment(store, watchStore, indexer, dealId, serviceDestinationPool, 1, digest)

        val planner = planner(store, indexer, watchStore)
        assertTrue("FINALIZE_DISPUTE" in planner.nextActions(record))
        val action = planner.request(record, DealActionBody("FINALIZE_DISPUTE"))
        assertEquals(ServiceActionType.FINALIZE_DISPUTE, action.type)
        assertEquals(1, action.reportKind)
        assertEquals(digest, action.paidDigest)
        assertEquals(openDestination.id, action.transaction.inputs.first().id)

        // Preserves existing error semantics when only finalized disputes or no disputes exist.
        indexer.disputes.remove(openDestination.id)
        val alreadyFinalized = assertFailsWith<IllegalArgumentException> {
            planner.request(record, DealActionBody("FINALIZE_DISPUTE"))
        }
        assertEquals("dispute is already finalized", alreadyFinalized.message)

        indexer.disputes.clear()
        val untracked = assertFailsWith<IllegalStateException> {
            planner.request(record, DealActionBody("FINALIZE_DISPUTE"))
        }
        assertEquals("untracked dispute", untracked.message)
    }

    @Test
    fun `nextActions and finalizeDispute handle two simultaneously open disputes by readiness active state reportKind and digest`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer(height = 490)
        val dealId = "d2".repeat(32)
        val record = dealRecord(dealId)
        store.putDeal(record)
        val dealBox = RosenBox(
            "deal-d2:0", indexer.manifest.dealScriptHash, 8_000_000, 100,
            listOf(RosenToken("cc".repeat(32), 1)),
            mapOf(
                4 to BytesValue(dealId.hexToBytes()),
                5 to BytesValue(ByteArray(32) { 9 }),
                6 to BytesListValue(listOf(serviceVault.hexToBytes(), serviceSourcePool.hexToBytes(), serviceDestinationPool.hexToBytes(), serviceSourcePool.hexToBytes())),
                7 to LongsValue(listOf(1, 100_000, 100, 1, 600, 1_000_000)),
                8 to BytesListValue(listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })),
            ),
        )
        indexer.deals[dealBox.id] = TrackedDeal(dealBox)

        // Source dispute (kind 0) is open and NOT ready (0 votes, deadline 600 > 491).
        // Destination dispute (kind 1) is open and READY (past deadline 480 < 491).
        val unreadySource = disputeBox(
            id = "disp-src-open:0",
            poolId = serviceSourcePool,
            dealId = dealId,
            reportKind = 0L,
            status = 0L,
            createdHeight = 420L,
            deadline = 600L,
        )
        val readyDestination = disputeBox(
            id = "disp-dst-open:0",
            poolId = serviceDestinationPool,
            dealId = dealId,
            reportKind = 1L,
            status = 0L,
            createdHeight = 300L,
            deadline = 480L,
        )
        indexer.disputes[unreadySource.id] = TrackedDispute(unreadySource)
        indexer.disputes[readyDestination.id] = TrackedDispute(readyDestination)
        val watchStore = InMemoryEvidenceWatchStore()
        val planner = planner(store, indexer, watchStore)

        // nextActions must detect the second open dispute even though the first is not ready.
        assertTrue("FINALIZE_DISPUTE" in planner.nextActions(record))

        // Automatic work() finalizes the ready destination dispute rather than failing on the unready source dispute.
        planner.work()
        val finalizedDest = store.actions(dealId).single { it.type == ServiceActionType.FINALIZE_DISPUTE }
        assertEquals(1, finalizedDest.reportKind)
        assertEquals(readyDestination.id, finalizedDest.transaction.inputs.first().id)

        // Advance past source deadline 600 while store has an active FINALIZE_DISPUTE only for old disp-dst-open:0.
        // An active action referencing a replaced box id (e.g. after a 6th vote) must not suppress selecting the
        // current dispute box id even when another ready open dispute with no active action is also tracked.
        indexer.apply(ChainTransaction("tick-601", 601, emptyList(), emptyList(), emptyList()))
        val replacedDest = readyDestination.copy(id = "disp-dst-open:1")
        indexer.disputes.clear()
        indexer.disputes[replacedDest.id] = TrackedDispute(replacedDest)
        indexer.disputes[unreadySource.id] = TrackedDispute(unreadySource)
        val afterReplacement = planner.request(record, DealActionBody("FINALIZE_DISPUTE"))
        assertEquals(1, afterReplacement.reportKind)
        assertEquals(replacedDest.id, afterReplacement.transaction.inputs.first().id)

        // Now replacedDest (FIRST in iteration order) has an active FINALIZE_DISPUTE matching its exact box id,
        // while unreadySource (SECOND) has none: withoutActive must skip replacedDest and pick unreadySource (kind 0).
        planner.work()
        val actions = store.actions(dealId).filter { it.type == ServiceActionType.FINALIZE_DISPUTE }
        assertEquals(setOf(0, 1), actions.map { it.reportKind }.toSet())
        assertTrue(actions.any { it.reportKind == 0 && it.transaction.inputs.first().id == unreadySource.id })

        // Explicit reportKind (non-default 1 and 0 when placed second), paidDigest matching, and unmatched/malformed digests.
        val digestSrc = "11".repeat(32)
        val digestDst = "22".repeat(32)
        val paidSource = disputeBox(
            id = "disp-src-paid:0",
            poolId = serviceSourcePool,
            dealId = dealId,
            reportKind = 0L,
            status = 0L,
            createdHeight = 300L,
            deadline = 600L,
            votes = List(5) { digestSrc.hexToBytes() } + List(3) { ByteArray(0) },
        )
        val paidDest = disputeBox(
            id = "disp-dst-paid:0",
            poolId = serviceDestinationPool,
            dealId = dealId,
            reportKind = 1L,
            status = 0L,
            createdHeight = 300L,
            deadline = 600L,
            votes = List(5) { digestDst.hexToBytes() } + List(3) { ByteArray(0) },
        )
        fun freshPaidPlanner(ordered: List<RosenBox>): ServiceActionPlanner {
            val s = InMemoryServiceStore()
            val idx = serviceTestIndexer(height = 490)
            s.putDeal(record)
            ordered.forEach { idx.disputes[it.id] = TrackedDispute(it) }
            val ws = InMemoryEvidenceWatchStore()
            registerCurrentPayment(s, ws, idx, dealId, serviceSourcePool, 0, digestSrc)
            registerCurrentPayment(s, ws, idx, dealId, serviceDestinationPool, 1, digestDst)
            return planner(s, idx, ws)
        }

        // reportKind = 1 selects the second open dispute rather than the first (source).
        val byKindDest = freshPaidPlanner(listOf(paidSource, paidDest))
            .request(record, DealActionBody("FINALIZE_DISPUTE", reportKind = 1))
        assertEquals(1, byKindDest.reportKind)
        assertEquals(digestDst, byKindDest.paidDigest)
        assertEquals(paidDest.id, byKindDest.transaction.inputs.first().id)

        // reportKind = 0 selects the second open dispute rather than the first (destination).
        val byKindSrc = freshPaidPlanner(listOf(paidDest, paidSource))
            .request(record, DealActionBody("FINALIZE_DISPUTE", reportKind = 0))
        assertEquals(0, byKindSrc.reportKind)
        assertEquals(digestSrc, byKindSrc.paidDigest)
        assertEquals(paidSource.id, byKindSrc.transaction.inputs.first().id)

        // paidDigest selects the second open dispute without reportKind.
        val digestPlanner = freshPaidPlanner(listOf(paidSource, paidDest))
        val byDigest = digestPlanner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = digestDst))
        assertEquals(1, byDigest.reportKind)
        assertEquals(digestDst, byDigest.paidDigest)
        assertEquals(paidDest.id, byDigest.transaction.inputs.first().id)

        // Unmatched, empty, and malformed paidDigest fail cleanly with "paid digest has no quorum".
        listOf("ff".repeat(32), "", "not-hex").forEach { badDigest ->
            val err = assertFailsWith<IllegalArgumentException> {
                digestPlanner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = badDigest))
            }
            assertEquals("paid digest has no quorum", err.message)
        }

        val badKind = assertFailsWith<IllegalArgumentException> {
            digestPlanner.request(record, DealActionBody("FINALIZE_DISPUTE", reportKind = 2))
        }
        assertEquals("invalid report kind", badKind.message)
    }

    @Test
    fun `isReadyToFinalize skips open dispute with missing stale or failing evidence and propagates cancellation`() = runTest {
        val dealId = "d3".repeat(32)
        val record = dealRecord(dealId)
        val digestSrc = "33".repeat(32)

        suspend fun runScenario(
            registerStamp: Boolean,
            connectorBehavior: suspend (PaymentStamp) -> Boolean,
        ): ServiceActionRecord {
            val store = InMemoryServiceStore()
            val indexer = serviceTestIndexer(height = 500)
            store.putDeal(record)
            // First open dispute has a 5-vote quorum on digestSrc (requires current evidence).
            val paidSource = disputeBox(
                id = "disp-src-ev:0",
                poolId = serviceSourcePool,
                dealId = dealId,
                reportKind = 0L,
                status = 0L,
                createdHeight = 200L,
                deadline = 380L,
                votes = List(5) { digestSrc.hexToBytes() } + List(3) { ByteArray(0) },
            )
            // Second open dispute has no quorum and is past deadline (ready to finalize not-paid).
            val expiredDest = disputeBox(
                id = "disp-dst-ev:0",
                poolId = serviceDestinationPool,
                dealId = dealId,
                reportKind = 1L,
                status = 0L,
                createdHeight = 300L,
                deadline = 480L,
            )
            indexer.disputes[paidSource.id] = TrackedDispute(paidSource)
            indexer.disputes[expiredDest.id] = TrackedDispute(expiredDest)
            val watchStore = InMemoryEvidenceWatchStore()
            if (registerStamp) {
                registerCurrentPayment(store, watchStore, indexer, dealId, serviceSourcePool, 0, digestSrc)
            }
            val p = planner(store, indexer, watchStore, moneroIsCurrent = connectorBehavior)
            return p.request(record, DealActionBody("FINALIZE_DISPUTE"))
        }

        // 1. Missing payment stamp on source dispute -> skips source and finalizes destination dispute.
        val missingEvidence = runScenario(registerStamp = false) { true }
        assertEquals(1, missingEvidence.reportKind)
        assertEquals("disp-dst-ev:0", missingEvidence.transaction.inputs.first().id)

        // 2. Stale evidence (isCurrent == false) on source dispute -> skips source and finalizes destination dispute.
        val staleEvidence = runScenario(registerStamp = true) { false }
        assertEquals(1, staleEvidence.reportKind)
        assertEquals("disp-dst-ev:0", staleEvidence.transaction.inputs.first().id)

        // 3. Connector throws non-cancellation error on source dispute -> skips source and finalizes destination dispute.
        val failingConnector = runScenario(registerStamp = true) { error("monero rpc down") }
        assertEquals(1, failingConnector.reportKind)
        assertEquals("disp-dst-ev:0", failingConnector.transaction.inputs.first().id)

        // 4. Connector throws CancellationException -> propagates instead of falling through to destination dispute.
        assertFailsWith<CancellationException> {
            runScenario(registerStamp = true) { throw CancellationException("cancelled") }
        }
    }

    private fun planner(
        store: InMemoryServiceStore,
        indexer: RosenIndexer,
        watchStore: InMemoryEvidenceWatchStore,
        moneroIsCurrent: suspend (PaymentStamp) -> Boolean = { true },
    ): ServiceActionPlanner {
        var fundingCounter = 0
        val executor = object : ServiceTransactionExecutor {
            override suspend fun execute(action: ServiceActionRecord): ServiceActionRecord {
                val broadcast = action.copy(state = ServiceOutboxState.BROADCAST, broadcastId = action.id)
                store.updateAction(broadcast)
                return broadcast
            }
            override suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord = action
        }
        val evidence = EvidenceCoordinator(
            listOf(StubEvidenceConnector("monero", 1, moneroIsCurrent), StubEvidenceConnector("ergo", 4)),
            watchStore,
            indexer.manifest.disputeMinNanoErg,
        )
        return ServiceActionPlanner(
            store, indexer, PoolAvlRegistry(indexer.manifest), VaultAvlRegistry(indexer.manifest),
            { _, _ ->
                fundingCounter++
                RosenBox(String.format("%064x", fundingCounter), "funding", 5_000_000, 99, emptyList(), emptyMap())
            },
            executor, evidence, clockSeconds = { 100 },
        )
    }

    private fun registerCurrentPayment(
        store: InMemoryServiceStore,
        watchStore: InMemoryEvidenceWatchStore,
        indexer: RosenIndexer,
        dealId: String,
        poolId: String,
        reportKind: Int,
        digest: String,
    ) {
        val chainKey = if (reportKind == 0) "monero" else "ergo"
        store.recordPaymentStamp(PaymentStampRecord(
            "7${reportKind}${digest.take(62)}",
            PaymentStamp(indexer.manifest.deploymentId.toHex(), poolId, dealId, reportKind, digest, "305", 0, "00".repeat(65)),
        ))
        watchStore.register(EvidenceWatch(
            chainKey, dealId, "0102".hexToBytes(), "address", ByteArray(32) { 1 }, ByteArray(32) { 5 }, reportKind,
            100_000uL, Long.MAX_VALUE / 2, 1,
            status = EvidenceWatchStatus.SIGNED, inclusionHeight = 1, inclusionBlockHash = "block", eventDigest = digest,
        ))
    }

    private fun disputeBox(
        id: String,
        poolId: String,
        dealId: String,
        reportKind: Long,
        status: Long,
        createdHeight: Long,
        deadline: Long,
        finalizedHeight: Long = 0L,
        votes: List<ByteArray> = List(8) { ByteArray(0) },
        paidDigest: ByteArray = ByteArray(0),
    ): RosenBox = RosenBox(
        id, "dispute", 1_000_000, createdHeight.toInt(),
        listOf(RosenToken(if (reportKind == 0L) "21".padStart(64, '0') else "22".padStart(64, '0'), 1)),
        mapOf(
            6 to LongsValue(listOf(createdHeight, deadline, reportKind, status, finalizedHeight)),
            7 to BytesListValue(listOf(poolId.hexToBytes(), dealId.hexToBytes())),
            8 to BytesListValue(votes),
            9 to BytesValue(paidDigest),
        ),
    )

    private fun dealRecord(dealId: String) = DealRecord(
        dealId, "06".repeat(32), "07".repeat(32), "bot", "0102", "03".repeat(65),
        "source", "deposit", "receiving", "08".repeat(32), "09".repeat(65), 100, Long.MAX_VALUE / 2,
    )

    private class StubEvidenceConnector(
        override val chainKey: String,
        override val wireChainId: Int,
        private val currentCheck: suspend (PaymentStamp) -> Boolean = { true },
    ) : EvidenceConnector {
        override suspend fun register(request: WatchRequest) = RegisterResult.Registered(request.encodedTerms.toHex())
        override suspend fun attest(request: EvidenceRequest) = error("unused")
        override suspend fun collect(request: EvidenceRequest) = error("unused")
        override suspend fun isCurrent(stamp: PaymentStamp): Boolean = currentCheck(stamp)
        override suspend fun checkReorgs() = Unit
        override suspend fun health() = ConnectorHealth(mapOf(chainKey to true))
    }
}
