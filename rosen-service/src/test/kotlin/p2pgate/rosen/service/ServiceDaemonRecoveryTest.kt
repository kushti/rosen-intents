package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.io.File
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.evidence.ConnectorHealth
import p2pgate.rosen.evidence.EvidenceConnector
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.EvidenceRequest
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.WatchRequest
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.RelayTransport
import p2pgate.rosen.operator.liveManifest
import sigmastate.crypto.DLogProtocol

class ServiceDaemonRecoveryTest {
    @Test
    fun `daemon workOnce recovers failed no-deal merge after node outage and reuses funding box`() = runTest {
        val harness = createNoDealHarness(initialSubmitFail = true)
        try {
            // Tick 1 at height 461: node rejects /transactions, leaving a FAILED no-deal merge holding its inputs.
            harness.daemon.workOnce()
            val afterOutage = harness.store.actions(harness.dealId).filter { it.type == ServiceActionType.NO_DEAL_MERGE }
            assertEquals(1, afterOutage.size)
            val failed = afterOutage.single()
            assertEquals(ServiceOutboxState.FAILED, failed.state)
            assertNotNull(failed.signedJson)
            assertNotNull(failed.broadcastId)
            assertEquals(1, harness.fundingCalls)

            // 20 blocks later, node is back up and still has the unspent vault input and single funding box.
            harness.submitFail = false
            harness.advance(481)

            // Tick 2: recover() marks the stale FAILED action REORGED, releasing inputs and the single funding box;
            // work() immediately rebuilds and broadcasts a replacement action on the same tick.
            harness.daemon.workOnce()
            assertEquals(ServiceOutboxState.REORGED, harness.store.action(failed.id)?.state)
            val noDeals = harness.store.actions(harness.dealId).filter { it.type == ServiceActionType.NO_DEAL_MERGE }
            assertEquals(2, noDeals.size)
            val replacement = noDeals.single { it.id != failed.id }
            assertEquals(ServiceOutboxState.BROADCAST, replacement.state, replacement.error)
            assertEquals(481, replacement.stateVersion)
            assertTrue(replacement.transaction.inputs.any { it.id == harness.singleFunding.id })
            assertEquals(2, harness.fundingCalls)

            // Tick 3 while replacement is in mempool: recover() keeps BROADCAST, work() does not rebuild or query funding.
            harness.inMempool += replacement.broadcastId!!
            harness.daemon.workOnce()
            assertEquals(2, harness.store.actions(harness.dealId).filter { it.type == ServiceActionType.NO_DEAL_MERGE }.size)
            assertEquals(ServiceOutboxState.BROADCAST, harness.store.action(replacement.id)?.state)
            assertEquals(2, harness.fundingCalls)

            // Tick 4 after replacement confirms in a block: recover() marks CONFIRMED.
            harness.confirm(replacement)
            harness.daemon.workOnce()
            assertEquals(ServiceOutboxState.CONFIRMED, harness.store.action(replacement.id)?.state)
            assertEquals(2, harness.fundingCalls)
        } finally {
            harness.close()
        }
    }

    @Test
    fun `daemon workOnce retries signed failure at same height and replaces stale unsigned failure`() = runTest {
        val harness = createNoDealHarness(initialSubmitFail = true)
        try {
            // Tick 1 at height 461 fails submission.
            harness.daemon.workOnce()
            val first = harness.store.actions(harness.dealId).single { it.type == ServiceActionType.NO_DEAL_MERGE }
            assertEquals(ServiceOutboxState.FAILED, first.state)
            val originalSignedJson = assertNotNull(first.signedJson)

            // Node recovers while height is still 461: workOnce() retries exact signedJson without creating a second action.
            harness.submitFail = false
            harness.daemon.workOnce()
            assertEquals(1, harness.store.actions(harness.dealId).filter { it.type == ServiceActionType.NO_DEAL_MERGE }.size)
            assertEquals(ServiceOutboxState.BROADCAST, harness.store.action(first.id)?.state)
            assertEquals(originalSignedJson, harness.lastSubmitted)
            assertEquals(1, harness.fundingCalls)
        } finally {
            harness.close()
        }

        val unsignedHarness = createNoDealHarness(initialSubmitFail = false)
        try {
            // Insert a stale unsigned FAILED action (signedJson == null, broadcastId == null) holding the deal/funding inputs.
            val staleTx = ChainTransaction(
                "stale-unsigned", 461,
                listOf(
                    unsignedHarness.indexer.vaults.getValue(serviceVault).box,
                    unsignedHarness.indexer.trackedDeal(unsignedHarness.dealId)!!.box,
                    unsignedHarness.singleFunding,
                ),
                emptyList(), emptyList(),
            )
            val stale = ServiceActionRecord(
                "aa".repeat(32), unsignedHarness.dealId, ServiceActionType.NO_DEAL_MERGE,
                state = ServiceOutboxState.FAILED, transaction = staleTx, requestHash = "bb".repeat(32),
                stateVersion = 461, error = "signing_failed", createdAt = 100, updatedAt = 100,
            )
            unsignedHarness.store.insertAction(stale)
            unsignedHarness.advance(462)

            unsignedHarness.daemon.workOnce()
            assertEquals(ServiceOutboxState.CANCELLED, unsignedHarness.store.action(stale.id)?.state)
            assertEquals("stale_state", unsignedHarness.store.action(stale.id)?.error)
            val replacement = unsignedHarness.store.actions(unsignedHarness.dealId)
                .single { it.type == ServiceActionType.NO_DEAL_MERGE && it.id != stale.id }
            assertEquals(ServiceOutboxState.BROADCAST, replacement.state, replacement.error)
            assertTrue(replacement.transaction.inputs.any { it.id == unsignedHarness.singleFunding.id })
        } finally {
            unsignedHarness.close()
        }
    }

    @Test
    fun `daemon workOnce cancels failed no-deal merge when another canonical tx spends vault box and recovers with single funding box`() = runTest {
        val harness = createNoDealHarness(initialSubmitFail = true)
        try {
            // Tick 1 at height 461 fails submission while holding vault1 and singleFunding.
            harness.daemon.workOnce()
            val dead = harness.store.actions(harness.dealId).single { it.type == ServiceActionType.NO_DEAL_MERGE }
            assertEquals(ServiceOutboxState.FAILED, dead.state)
            val spentVault = harness.indexer.vaults.getValue(serviceVault).box

            // Outside canonical tx at height 462 spends vault1 into vault2; node comes back up.
            harness.submitFail = false
            val replacementVault = harness.realBox(spentVault.copy(
                id = "",
                creationHeight = 462,
                transactionId = "ee".repeat(32),
                outputIndex = 0,
            ))
            val outsideTx = ChainTransaction("ee".repeat(32), 462, listOf(spentVault), emptyList(), listOf(replacementVault))
            harness.indexer.vaults[serviceVault] = TrackedVault(replacementVault)
            harness.indexer.apply(ChainTransaction("height-462", 462, emptyList(), emptyList(), emptyList()))
            harness.store.recordBlock(ChainBlock("blk-462", "parent-462", 462, listOf(outsideTx)), harness.indexer.snapshot())

            // Tick 2: reconcile() detects spent vault1 in journal -> CANCELLED("input_spent"), releasing singleFunding;
            // work() immediately rebuilds against vault2 reusing singleFunding and broadcasts.
            harness.daemon.workOnce()
            assertEquals(ServiceOutboxState.CANCELLED, harness.store.action(dead.id)?.state)
            assertEquals("input_spent", harness.store.action(dead.id)?.error)
            val replacement = harness.store.actions(harness.dealId)
                .single { it.type == ServiceActionType.NO_DEAL_MERGE && it.id != dead.id }
            assertEquals(ServiceOutboxState.BROADCAST, replacement.state, replacement.error)
            assertTrue(replacement.transaction.inputs.any { it.id == replacementVault.id })
            assertTrue(replacement.transaction.inputs.any { it.id == harness.singleFunding.id })
        } finally {
            harness.close()
        }
    }

    @Test
    fun `daemon workOnce recovers failed dispute finalization after sixth vote and after outside finalization with single funding box`() = runTest {
        // Part A: sixth vote mined after quorum replaces the dispute box while a failed finalization held it.
        val sixthVoteHarness = createDisputeFinalizationHarness(initialSubmitFail = true)
        try {
            sixthVoteHarness.daemon.workOnce()
            val dead = sixthVoteHarness.store.actions(sixthVoteHarness.dealId).single { it.type == ServiceActionType.FINALIZE_DISPUTE }
            assertEquals(ServiceOutboxState.FAILED, dead.state)
            val oldDispute = sixthVoteHarness.currentDispute()

            // A 6th vote spends oldDispute and creates newDispute with 6 votes in a canonical block.
            sixthVoteHarness.submitFail = false
            val votesWithSixth = oldDispute.byteLists(8).toMutableList().also { it[5] = sixthVoteHarness.paidDigest.hexToBytes() }
            val newDispute = sixthVoteHarness.realBox(oldDispute.copy(
                id = "",
                creationHeight = 227,
                registers = oldDispute.registers + (8 to BytesListValue(votesWithSixth)),
                transactionId = "d6".repeat(32),
                outputIndex = 0,
            ))
            val sixthVoteTx = ChainTransaction("d6".repeat(32), 227, listOf(oldDispute), emptyList(), listOf(newDispute))
            sixthVoteHarness.indexer.disputes.remove(oldDispute.id)
            sixthVoteHarness.indexer.disputes[newDispute.id] = TrackedDispute(newDispute)
            sixthVoteHarness.indexer.apply(ChainTransaction("height-227", 227, emptyList(), emptyList(), emptyList()))
            sixthVoteHarness.store.recordBlock(ChainBlock("blk-227", "parent-227", 227, listOf(sixthVoteTx)), sixthVoteHarness.indexer.snapshot())

            sixthVoteHarness.daemon.workOnce()
            assertEquals(ServiceOutboxState.CANCELLED, sixthVoteHarness.store.action(dead.id)?.state)
            assertEquals("input_spent", sixthVoteHarness.store.action(dead.id)?.error)
            val rebuilt = sixthVoteHarness.store.actions(sixthVoteHarness.dealId)
                .single { it.type == ServiceActionType.FINALIZE_DISPUTE && it.id != dead.id }
            assertEquals(ServiceOutboxState.BROADCAST, rebuilt.state, rebuilt.error)
            assertTrue(rebuilt.transaction.inputs.any { it.id == newDispute.id })
            assertTrue(rebuilt.transaction.inputs.any { it.id == sixthVoteHarness.singleFunding.id })
        } finally {
            sixthVoteHarness.close()
        }

        // Part B: outside operator finalization wins the block; service cancels its lost finalization,
        // releases the single funding box, and immediately broadcasts SOURCE_DISPUTE_REPORT.
        val outsideWinHarness = createDisputeFinalizationHarness(initialSubmitFail = true)
        try {
            outsideWinHarness.daemon.workOnce()
            val lost = outsideWinHarness.store.actions(outsideWinHarness.dealId).single { it.type == ServiceActionType.FINALIZE_DISPUTE }
            assertEquals(ServiceOutboxState.FAILED, lost.state)
            val oldDispute = outsideWinHarness.currentDispute()

            outsideWinHarness.submitFail = false
            val finalizedDispute = outsideWinHarness.realBox(oldDispute.copy(
                id = "",
                creationHeight = 227,
                registers = oldDispute.registers +
                    (6 to LongsValue(listOf(oldDispute.longs(6)[0], oldDispute.longs(6)[1], 0L, 1L, 227L))) +
                    (9 to BytesValue(outsideWinHarness.paidDigest.hexToBytes())),
                transactionId = "d7".repeat(32),
                outputIndex = 0,
            ))
            val outsideFinalTx = ChainTransaction("d7".repeat(32), 227, listOf(oldDispute), emptyList(), listOf(finalizedDispute))
            outsideWinHarness.indexer.disputes.remove(oldDispute.id)
            outsideWinHarness.indexer.disputes[finalizedDispute.id] = TrackedDispute(finalizedDispute)
            outsideWinHarness.indexer.apply(ChainTransaction("height-227", 227, emptyList(), emptyList(), emptyList()))
            outsideWinHarness.store.recordBlock(ChainBlock("blk-227", "parent-227", 227, listOf(outsideFinalTx)), outsideWinHarness.indexer.snapshot())

            outsideWinHarness.daemon.workOnce()
            assertEquals(ServiceOutboxState.CANCELLED, outsideWinHarness.store.action(lost.id)?.state)
            assertEquals("input_spent", outsideWinHarness.store.action(lost.id)?.error)
            val report = outsideWinHarness.store.actions(outsideWinHarness.dealId)
                .single { it.type == ServiceActionType.SOURCE_DISPUTE_REPORT }
            assertEquals(ServiceOutboxState.BROADCAST, report.state, report.error)
            assertTrue(report.transaction.inputs.any { it.id == outsideWinHarness.singleFunding.id })
        } finally {
            outsideWinHarness.close()
        }
    }

    @Test
    fun `finalizeDispute validates requested digest and requires matching dispute input box id`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer(height = 500)
        val dealId = "d4".repeat(32)
        val record = dummyDeal(dealId)
        store.putDeal(record)
        val digestA = "aa".repeat(32)
        val digestB = "bb".repeat(32)
        val openDestDispute = RosenBox(
            "disp-dst:0", indexer.manifest.disputeScriptHash, 1_000_000, 300,
            listOf(RosenToken("22".padStart(64, '0'), 1)),
            mapOf(
                6 to LongsValue(listOf(300, 480, 1, 0, 0)),
                7 to BytesListValue(listOf(serviceDestinationPool.hexToBytes(), dealId.hexToBytes())),
                8 to BytesListValue(List(5) { digestA.hexToBytes() } + List(3) { ByteArray(0) }),
                9 to BytesValue(ByteArray(0)),
            ),
        )
        indexer.disputes[openDestDispute.id] = TrackedDispute(openDestDispute)
        store.recordPaymentStamp(PaymentStampRecord(
            "71".repeat(32),
            PaymentStamp(indexer.manifest.deploymentId.toHex(), serviceDestinationPool, dealId, 1, digestA, "305", 0, "00".repeat(65)),
        ))

        var fundingQueries = 0
        val executor = object : ServiceTransactionExecutor {
            override suspend fun execute(action: ServiceActionRecord): ServiceActionRecord = action
            override suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord = action
        }
        val watchStore = InMemoryEvidenceWatchStore()
        watchStore.register(p2pgate.rosen.evidence.EvidenceWatch(
            "ergo", dealId, "0102".hexToBytes(), "address", ByteArray(32) { 1 }, ByteArray(32) { 5 }, 1,
            100_000uL, Long.MAX_VALUE / 2, 1,
            status = p2pgate.rosen.evidence.EvidenceWatchStatus.SIGNED, inclusionHeight = 1, inclusionBlockHash = "block", eventDigest = digestA,
        ))
        val evidence = EvidenceCoordinator(
            listOf(AlwaysCurrentConnector("ergo", 4)),
            watchStore,
            indexer.manifest.disputeMinNanoErg,
        )
        val planner = ServiceActionPlanner(
            store, indexer, PoolAvlRegistry(indexer.manifest), VaultAvlRegistry(indexer.manifest),
            { _, _ -> fundingQueries++; error("funding queried") },
            executor, evidence, clockSeconds = { 100 },
        )

        val activeDestFinalize = dummyAction(
            "e1".repeat(32), dealId, ServiceActionType.FINALIZE_DISPUTE, ServiceOutboxState.BROADCAST,
            reportKind = 1, paidDigest = digestA, inputs = listOf(openDestDispute),
        )
        store.insertAction(activeDestFinalize)

        // Matches active action when reportKind, paidDigest, and dispute input box id all match.
        assertEquals(activeDestFinalize.id, planner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = digestA)).id)
        assertEquals(activeDestFinalize.id, planner.request(record, DealActionBody("FINALIZE_DISPUTE")).id)
        assertEquals(0, fundingQueries)

        // Requesting another digest validates digestB's quorum instead of silently returning digestA's active action.
        val wrongDigestError = assertFailsWith<IllegalArgumentException> {
            planner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = digestB))
        }
        assertTrue(wrongDigestError.message.orEmpty().contains("no quorum"))
        assertEquals(0, fundingQueries)

        // Replacing openDestDispute with a newer dispute box id does not match the stale action spending the old box id.
        val newerDestDispute = openDestDispute.copy(id = "disp-dst:1")
        indexer.disputes.remove(openDestDispute.id)
        indexer.disputes[newerDestDispute.id] = TrackedDispute(newerDestDispute)
        assertFailsWith<IllegalStateException> {
            planner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = digestA))
        }
        assertEquals(1, fundingQueries)
    }

    @Test
    fun `daemon workOnce isolates evidence failures runs recover before work and propagates cancellation from evidence and executor node calls`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer(height = 500)
        val events = mutableListOf<String>()
        val dealId = "10".repeat(32)
        val deal = dummyDeal(dealId)
        store.putDeal(deal)
        val dealBox = RosenBox(
            "deal-10:0", indexer.manifest.dealScriptHash, 8_000_000, 100,
            listOf(RosenToken("cc".repeat(32), 1)),
            mapOf(
                4 to BytesValue(dealId.hexToBytes()),
                5 to BytesValue(ByteArray(32) { 9 }),
                6 to BytesListValue(listOf(serviceVault.hexToBytes(), serviceSourcePool.hexToBytes(), serviceDestinationPool.hexToBytes(), serviceSourcePool.hexToBytes())),
                7 to LongsValue(listOf(1, 100_000, 100, 0, 0, 1_000_000)),
                8 to BytesListValue(listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })),
            ),
        )
        indexer.deals[dealBox.id] = TrackedDeal(dealBox)
        indexer.registerActionGenesis(
            RosenBox(
                "refund-10:0", indexer.manifest.actionScripts.getValue(indexer.manifest.noDealMergeActionNft),
                1_000_000, 90, listOf(RosenToken(indexer.manifest.noDealMergeActionNft, 1)), emptyMap(),
            ),
            indexer.manifest.noDealMergeActionNft,
        )
        val action = dummyAction("20".repeat(32), dealId, ServiceActionType.COMMIT, ServiceOutboxState.FAILED)
        store.insertAction(action)
        val executor = object : ServiceTransactionExecutor {
            override suspend fun execute(action: ServiceActionRecord): ServiceActionRecord = action
            override suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord {
                events += "recover:${action.id}"
                return action
            }
        }
        val orchestrator = object : ServiceOrchestrator {
            var cancelOnRefresh = false
            override suspend fun startCommit(deal: DealRecord): ServiceActionRecord? = null
            override suspend fun submitProof(deal: DealRecord, request: PaymentProofBody) = error("unused")
            override suspend fun requestAction(deal: DealRecord, request: DealActionBody) = error("unused")
            override fun nextActions(deal: DealRecord): List<String> = emptyList()
            override suspend fun refreshEvidence() {
                events += "refresh"
                if (cancelOnRefresh) throw CancellationException("cancelled")
                error("rpc unavailable")
            }
            override suspend fun evidenceHealth(): Map<String, Map<String, Boolean>> {
                events += "health"
                error("health unavailable")
            }
        }
        val planner = ServiceActionPlanner(
            store, indexer, PoolAvlRegistry(indexer.manifest), VaultAvlRegistry(indexer.manifest),
            { _, _ -> events += "work"; error("stop after proving order") },
            executor, EvidenceCoordinator(emptyList(), InMemoryEvidenceWatchStore(), 1_000_000),
            clockSeconds = { 100 },
        )
        val daemon = buildDaemon(store, indexer, orchestrator, planner)

        daemon.workOnce()
        assertEquals(listOf("health", "refresh", "recover:${action.id}", "work"), events)

        events.clear()
        orchestrator.cancelOnRefresh = true
        assertFailsWith<CancellationException> { daemon.workOnce() }
        assertEquals(listOf("health", "refresh"), events)

        // Cancellation inside AppkitServiceTransactionExecutor node calls must propagate without marking FAILED.
        val cancelHarness = createNoDealHarness(initialSubmitFail = false)
        try {
            cancelHarness.cancelOnSubmit = true
            assertFailsWith<CancellationException> { cancelHarness.daemon.workOnce() }
            val signed = cancelHarness.store.actions(cancelHarness.dealId).single { it.type == ServiceActionType.NO_DEAL_MERGE }
            assertEquals(ServiceOutboxState.SIGNED, signed.state)

            // Cancellation during reconcile's transactionById lookup also propagates without changing SIGNED.
            cancelHarness.cancelOnSubmit = false
            cancelHarness.cancelOnQuery = true
            assertFailsWith<CancellationException> { cancelHarness.daemon.workOnce() }
            assertEquals(ServiceOutboxState.SIGNED, cancelHarness.store.action(signed.id)?.state)

            // Cancellation during reconcile's resubmit also propagates without changing SIGNED.
            cancelHarness.cancelOnQuery = false
            cancelHarness.cancelOnSubmit = true
            assertFailsWith<CancellationException> { cancelHarness.daemon.workOnce() }
            assertEquals(ServiceOutboxState.SIGNED, cancelHarness.store.action(signed.id)?.state)
        } finally {
            cancelHarness.close()
        }
    }

    @Test
    fun `planner active-action guards with real inputs and loop isolation prevent one deal or action from starving others`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer(height = 300)
        var fundingQueries = 0
        val reconciled = mutableListOf<String>()
        val executor = object : ServiceTransactionExecutor {
            override suspend fun execute(action: ServiceActionRecord): ServiceActionRecord = action
            override suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord {
                if (action.id == "a1".repeat(32)) error("reconcile boom")
                reconciled += action.id
                return action
            }
        }
        val planner = ServiceActionPlanner(
            store, indexer, PoolAvlRegistry(indexer.manifest), VaultAvlRegistry(indexer.manifest),
            { _, _ -> fundingQueries++; error("funding must not be queried") },
            executor, EvidenceCoordinator(emptyList(), InMemoryEvidenceWatchStore(), 1_000_000),
            clockSeconds = { 100 },
        )

        // recover() isolates per-action failures.
        store.insertAction(dummyAction("a1".repeat(32), "d1".repeat(32), ServiceActionType.NO_DEAL_MERGE, ServiceOutboxState.FAILED, createdAt = 1))
        store.insertAction(dummyAction("a2".repeat(32), "d2".repeat(32), ServiceActionType.USER_PAYOUT, ServiceOutboxState.FAILED, createdAt = 2))
        planner.recover()
        assertEquals(listOf("a2".repeat(32)), reconciled)

        // Active-action guards match real current box inputs without querying funding.
        val dealId = "d3".repeat(32)
        val record = dummyDeal(dealId)
        store.putDeal(record)
        val vaultBox = indexer.vaults.getValue(serviceVault).box
        val sourcePoolBox = indexer.pools.getValue(serviceSourcePool).box
        val dealStatus0 = RosenBox(
            "deal-d3:0", indexer.manifest.dealScriptHash, 8_000_000, 100,
            listOf(RosenToken("cc".repeat(32), 1)),
            mapOf(
                4 to BytesValue(dealId.hexToBytes()),
                5 to BytesValue(ByteArray(32) { 9 }),
                6 to BytesListValue(listOf(serviceVault.hexToBytes(), serviceSourcePool.hexToBytes(), serviceDestinationPool.hexToBytes(), serviceSourcePool.hexToBytes())),
                7 to LongsValue(listOf(1, 100_000, 100, 0, 0, 1_000_000)),
                8 to BytesListValue(listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })),
            ),
        )
        indexer.deals[dealStatus0.id] = TrackedDeal(dealStatus0)

        // Open dispute at height 300 (inside [220, 460]).
        val activeOpen = dummyAction(
            "b5".repeat(32), dealId, ServiceActionType.OPEN_DISPUTE, ServiceOutboxState.BROADCAST,
            reportKind = 0, inputs = listOf(dealStatus0, sourcePoolBox),
        )
        store.insertAction(activeOpen)
        assertEquals(activeOpen.id, planner.request(record, DealActionBody("OPEN_DISPUTE", reportKind = 0)).id)

        // Paid source dispute -> active SOURCE_DISPUTE_REPORT.
        val paidSourceDispute = RosenBox(
            "disp-paid:0", indexer.manifest.disputeScriptHash, 1_000_000, 250,
            listOf(RosenToken("21".padStart(64, '0'), 1)),
            mapOf(
                6 to LongsValue(listOf(250, 430, 0, 1, 290)),
                7 to BytesListValue(listOf(serviceSourcePool.hexToBytes(), dealId.hexToBytes())),
                8 to BytesListValue(List(8) { ByteArray(0) }),
                9 to BytesValue("99".repeat(32).hexToBytes()),
            ),
        )
        indexer.disputes[paidSourceDispute.id] = TrackedDispute(paidSourceDispute)
        val activeSourceDispute = dummyAction(
            "b4".repeat(32), dealId, ServiceActionType.SOURCE_DISPUTE_REPORT, ServiceOutboxState.BROADCAST,
            reportKind = 0, inputs = listOf(dealStatus0, paidSourceDispute, sourcePoolBox),
        )
        store.insertAction(activeSourceDispute)
        assertEquals(activeSourceDispute.id, planner.request(record, DealActionBody("SOURCE_DISPUTE_REPORT")).id)

        // Advance to height 500 (past sourceTimeout 460) -> active NO_DEAL_MERGE.
        indexer.disputes.clear()
        indexer.apply(ChainTransaction("timeout-window", 500, emptyList(), emptyList(), emptyList()))
        val activeNoDeal = dummyAction(
            "b1".repeat(32), dealId, ServiceActionType.NO_DEAL_MERGE, ServiceOutboxState.BROADCAST,
            inputs = listOf(vaultBox, dealStatus0),
        )
        store.insertAction(activeNoDeal)
        assertEquals(activeNoDeal.id, planner.request(record, DealActionBody("NO_DEAL_MERGE")).id)

        // Deal status 1 past service deadline -> active USER_PAYOUT.
        val dealStatus1 = dealStatus0.copy(
            id = "deal-d3:1",
            registers = dealStatus0.registers + (7 to LongsValue(listOf(1, 100_000, 100, 1, 250, 1_000_000))),
        )
        indexer.deals.clear()
        indexer.deals[dealStatus1.id] = TrackedDeal(dealStatus1)
        val activePayout = dummyAction(
            "b2".repeat(32), dealId, ServiceActionType.USER_PAYOUT, ServiceOutboxState.BROADCAST,
            inputs = listOf(vaultBox, dealStatus1),
        )
        store.insertAction(activePayout)
        assertEquals(activePayout.id, planner.request(record, DealActionBody("USER_PAYOUT")).id)
        assertEquals(0, fundingQueries)

        // work() isolates a failing deal so a subsequent deal still runs.
        val isolatedStore = InMemoryServiceStore()
        val isolatedIndexer = serviceTestIndexer(height = 500)
        val badDeal = dummyDeal("f1".repeat(32), encodedTerms = "not-valid-terms")
        val secondDealId = "f2".repeat(32)
        val secondDeal = dummyDeal(secondDealId)
        isolatedStore.putDeal(badDeal)
        isolatedStore.putDeal(secondDeal)
        val dealBox = RosenBox(
            "deal-f2:0", isolatedIndexer.manifest.dealScriptHash, 8_000_000, 100,
            listOf(RosenToken("cc".repeat(32), 1)),
            mapOf(
                4 to BytesValue(secondDealId.hexToBytes()),
                5 to BytesValue(ByteArray(32) { 9 }),
                6 to BytesListValue(listOf(serviceVault.hexToBytes(), serviceSourcePool.hexToBytes(), serviceDestinationPool.hexToBytes(), serviceSourcePool.hexToBytes())),
                7 to LongsValue(listOf(1, 100_000, 100, 0, 0, 1_000_000)),
                8 to BytesListValue(listOf(ByteArray(32) { 1 }, ByteArray(32) { 2 })),
            ),
        )
        isolatedIndexer.deals[dealBox.id] = TrackedDeal(dealBox)
        isolatedIndexer.registerActionGenesis(
            RosenBox(
                "refund-act:0", isolatedIndexer.manifest.actionScripts.getValue(isolatedIndexer.manifest.noDealMergeActionNft),
                1_000_000, 90, listOf(RosenToken(isolatedIndexer.manifest.noDealMergeActionNft, 1)), emptyMap(),
            ),
            isolatedIndexer.manifest.noDealMergeActionNft,
        )
        isolatedIndexer.apply(ChainTransaction("tick", 500, emptyList(), emptyList(), emptyList()))
        var secondDealFundingReached = false
        val isolatedPlanner = ServiceActionPlanner(
            isolatedStore, isolatedIndexer, PoolAvlRegistry(isolatedIndexer.manifest), VaultAvlRegistry(isolatedIndexer.manifest),
            { _, _ -> secondDealFundingReached = true; error("expected funding call for second deal") },
            executor, EvidenceCoordinator(emptyList(), InMemoryEvidenceWatchStore(), 1_000_000),
            clockSeconds = { 100 },
        )
        isolatedPlanner.work()
        assertTrue(secondDealFundingReached, "failure on first deal must not starve second deal")
    }

    @Test
    fun `daemon workOnce recovers failed no-deal merge with PostgresServiceStore and reuses single funding box`() = runTest {
        val postgres = EmbeddedPostgres.builder().start()
        val jdbc = postgres.getJdbcUrl("postgres", "postgres")
        try {
            PostgresServiceStore(jdbc).use { pgStore ->
                val harness = createNoDealHarness(initialSubmitFail = true, backingStore = pgStore)
                try {
                    harness.daemon.workOnce()
                    val failed = pgStore.actions(harness.dealId).single { it.type == ServiceActionType.NO_DEAL_MERGE }
                    assertEquals(ServiceOutboxState.FAILED, failed.state)

                    harness.submitFail = false
                    harness.advance(462)
                    harness.daemon.workOnce()

                    assertEquals(ServiceOutboxState.REORGED, pgStore.action(failed.id)?.state)
                    val replacement = pgStore.actions(harness.dealId)
                        .single { it.type == ServiceActionType.NO_DEAL_MERGE && it.id != failed.id }
                    assertNotEquals(failed.id, replacement.id)
                    assertEquals(ServiceOutboxState.BROADCAST, replacement.state, replacement.error)
                    assertTrue(replacement.transaction.inputs.any { it.id == harness.singleFunding.id })
                } finally {
                    harness.close()
                }
            }
        } finally {
            postgres.close()
        }
    }

    private class NoDealHarness(
        val store: ServiceStore,
        val indexer: RosenIndexer,
        val daemon: ServiceDaemon,
        val dealId: String,
        val singleFunding: RosenBox,
        private val node: RosenErgoNode,
        private val poolAvl: PoolAvlRegistry,
        private val vaultAvl: VaultAvlRegistry,
        val realBox: (RosenBox) -> RosenBox,
        val inMempool: MutableSet<String>,
        var submitFail: Boolean,
        var cancelOnSubmit: Boolean = false,
        var cancelOnQuery: Boolean = false,
        var fundingCalls: Int = 0,
        var lastSubmitted: String = "",
    ) {
        fun advance(height: Int) {
            val empty = ChainTransaction("height-$height", height, emptyList(), emptyList(), emptyList())
            indexer.apply(empty)
            store.recordBlock(ChainBlock("blk-$height", "parent-$height", height, listOf(empty)), indexer.snapshot())
        }

        fun confirm(action: ServiceActionRecord) {
            val canonical = action.transaction.copy(
                id = action.broadcastId!!,
                outputs = action.transaction.outputs.mapIndexed { index, output ->
                    realBox(output.copy(transactionId = action.broadcastId, outputIndex = index))
                },
            )
            assertTrue(indexer.apply(canonical))
            poolAvl.apply(canonical)
            vaultAvl.apply(canonical)
            store.recordBlock(ChainBlock(canonical.id, "parent-${canonical.height}", canonical.height, listOf(canonical)), indexer.snapshot())
        }

        fun close() = node.close()
    }

    private class DisputeHarness(
        val store: ServiceStore,
        val indexer: RosenIndexer,
        val daemon: ServiceDaemon,
        val dealId: String,
        val paidDigest: String,
        val singleFunding: RosenBox,
        private val node: RosenErgoNode,
        val realBox: (RosenBox) -> RosenBox,
        var submitFail: Boolean,
    ) {
        fun currentDispute(): RosenBox = indexer.disputes.values.single { it.box.byteLists(7)[1].toHex() == dealId }.box
        fun close() = node.close()
    }

    private suspend fun createNoDealHarness(
        initialSubmitFail: Boolean,
        backingStore: ServiceStore = InMemoryServiceStore(),
    ): NoDealHarness {
        val dlog = DLogProtocol.DLogProverInput(serviceOwner)
        val fundingAddress = Address.fromSigmaBoolean(dlog.publicImage(), NetworkType.MAINNET).toString()
        val poolId = "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45"
        val disputeToken = "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b"
        val operatorToken = "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c"
        val manifest = liveManifest(poolId, disputeToken, operatorToken, "ee".repeat(32), fundingAddress, listOf(
            "a727e720fce7d52dd6429db7d727de090a4bb0c3f0857c7c03c33416d5694df6",
            "0d4b5d8392f3626b88c1e25020b7776abe45a0178b5b704ae5ab3b49a44784d2",
            "4c4283962aa26ea330b6bac09b6b26ccbfa12a0c8948220719b56a4d7158a099",
            "357ee9bf0a67266524c3c353af56022003e5a725a99dbbddab8cc612262d5e07",
            "9fc987615a0deab32d0a2250c62c93dc6dd4fb02dfee5f8524aa52cfd3a54b03",
            "019a15e137f59cd3014b5442bd1a332393d408493e95f82addd36a0f2af5a776",
            "1a".repeat(32),
        ))
        val contracts = RosenRuntimeContracts(manifest, "mainnet")
        val fundingTree = SigmaBridge.p2pkTree(dlog.publicImage())
        val adapter = contracts.adapter(mapOf(
            SigmaBridge.blake2b256(fundingTree.bytes()).toHex() to fundingTree,
            ServiceTransactionSupport.minerFeeScriptHash to ServiceTransactionSupport.minerFeeTree,
        ))
        fun realBox(box: RosenBox): RosenBox = box.copy(id = adapter.box(box).id().toHex())

        val operatorKeys = (0 until 8).map { RosenSchnorr.publicKey(BigInteger.valueOf(1001L + it)) }
        val tracker = realBox(RosenBox(
            "", manifest.poolScriptHash, 10_000_000, 90,
            listOf(RosenToken(poolId, 1), RosenToken(disputeToken, 100_000_000)),
            mapOf(
                4 to BytesListValue(operatorKeys), 5 to TreeValue(SigmaBridge.avlDigest(SigmaBridge.avlEmptyInsertOnly(40, 32).tree())),
                6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000)), 7 to BytesValue(manifest.uiRecipientHash),
                8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
                9 to BytesListValue(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes())),
            ),
            "ab".repeat(32), 0,
        ))
        val collateral = "aa".repeat(32)
        val dealToken = "cc".repeat(32)
        val vault = realBox(RosenBox(
            "", manifest.vaultScriptHash, 100_000_000, 90,
            listOf(RosenToken(serviceVault, 1), RosenToken(collateral, 1_000_000), RosenToken(dealToken, 100)),
            mapOf(
                4 to GroupValue(RosenSchnorr.publicKey(serviceOwner)), 5 to TreeValue(manifest.vaultEmptyTree),
                6 to LongValue(0), 7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
            ),
            "bc".repeat(32), 0,
        ))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolId] = TrackedPool(tracker)
        indexer.vaults[serviceVault] = TrackedVault(vault)
        indexer.apply(ChainTransaction("init", 100, emptyList(), emptyList(), emptyList()))

        val terms = RosenDealTerms(
            serviceVault.hexToBytes(), 1, 1, ByteArray(32) { 1 },
            ByteArray(32) { 2 }, ByteArray(32) { 3 }, SigmaBridge.blake2b256(fundingTree.bytes()),
            1_000_000, 2, ByteArray(32) { 5 }, ByteArray(32) { 6 }, 950_000, 100,
            poolId.hexToBytes(), poolId.hexToBytes(), 100_000, 2_000_000,
        )
        val signature = RosenSchnorr.sign(serviceOwner, RosenProtocol.serviceMessage(terms.encode()))
        backingStore.putDeal(DealRecord(
            terms.dealId.toHex(), "06".repeat(32), "07".repeat(32), "bot", terms.encode().toHex(), signature.toHex(),
            "source", "deposit", "receiving", "08".repeat(32), "09".repeat(65), 100, Long.MAX_VALUE / 2, fundingTree.bytes().toHex(),
        ))
        repeat(5) { index ->
            val secret = BigInteger.valueOf(1001L + index)
            val stamp = PreDealStamp(
                manifest.deploymentId.toHex(), poolId, serviceVault, "1", terms.dealId.toHex(), index,
                RosenSchnorr.sign(secret, RosenProtocol.preDealMessage(poolId.hexToBytes(), terms.dealId)).toHex(), (Long.MAX_VALUE / 2).toString(),
            )
            backingStore.recordPreDealStamp(PreDealStampRecord("1$index".padStart(64, '0'), stamp))
        }
        val vaultAvl = VaultAvlRegistry(manifest)
        vaultAvl.rebuild(listOf(ChainTransaction("genesis", 1, emptyList(), emptyList(), listOf(vault.copy(registers = vault.registers + (6 to LongValue(-1)))))))
        val poolAvl = PoolAvlRegistry(manifest)
        poolAvl.rebuild(listOf(ChainTransaction("pool-genesis", 1, emptyList(), emptyList(), listOf(tracker.copy(
            tokens = listOf(tracker.tokens[0], tracker.tokens[1], RosenToken(operatorToken, 8)),
            registers = tracker.registers + (4 to BytesListValue(List(8) { ByteArray(0) })) + (6 to LongsValue(listOf(0, 5, 180, 50_000, 500_000_000))),
        )))))

        val commitFunding = realBox(RosenBox(
            "", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "c1".repeat(32), 0,
        ))
        val singleFunding = realBox(RosenBox(
            "", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "c2".repeat(32), 0,
        ))
        val inMempool = mutableSetOf<String>()
        lateinit var harnessRef: NoDealHarness
        var submitAllowedForCommit = true
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/transactions" -> {
                    if (!submitAllowedForCommit && harnessRef.cancelOnSubmit) throw CancellationException("submit cancelled")
                    val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    if (!submitAllowedForCommit && harnessRef.submitFail) {
                        respond("node unavailable", HttpStatusCode.InternalServerError)
                    } else {
                        if (!submitAllowedForCommit) harnessRef.lastSubmitted = body
                        val id = Regex("\"id\":\"([0-9a-f]{64})\"").find(body)?.groupValues?.get(1)
                            ?: return@MockEngine respond("missing id", HttpStatusCode.BadRequest)
                        respond("\"$id\"", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
                    }
                }
                path.startsWith("/blockchain/transaction/byId/") -> {
                    if (!submitAllowedForCommit && harnessRef.cancelOnQuery) throw CancellationException("query cancelled")
                    respond("missing", HttpStatusCode.NotFound)
                }
                path.startsWith("/transactions/unconfirmed/byTransactionId/") -> {
                    val txId = path.substringAfterLast('/')
                    if (txId in inMempool) respond("{}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
                    else respond("missing", HttpStatusCode.NotFound)
                }
                path.startsWith("/utxo/withPool/byId/") -> {
                    val boxId = path.substringAfterLast('/')
                    val currentVault = indexer.vaults.getValue(serviceVault).box.id
                    if (!submitAllowedForCommit && !harnessRef.submitFail && boxId == currentVault) {
                        respond("{}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
                    } else respond("missing", HttpStatusCode.NotFound)
                }
                else -> respond("missing", HttpStatusCode.NotFound)
            }
        })
        val node = RosenErgoNode("http://node", client)
        val executor = AppkitServiceTransactionExecutor(backingStore, contracts, "mainnet", fundingTree, node, serviceOwner, indexer)
        val evidence = EvidenceCoordinator(emptyList(), InMemoryEvidenceWatchStore(), manifest.disputeMinNanoErg)
        var commitDone = false
        val planner = ServiceActionPlanner(
            backingStore, indexer, poolAvl, vaultAvl,
            { _, excluded ->
                if (!commitDone) commitFunding
                else {
                    harnessRef.fundingCalls++
                    require(singleFunding.id !in excluded) { "single funding box is excluded" }
                    singleFunding
                }
            },
            executor, evidence, clockSeconds = { 100 },
        )

        val commitAction = assertNotNull(planner.commitReady(terms.dealId.toHex()))
        assertEquals(ServiceOutboxState.BROADCAST, commitAction.state, commitAction.error)
        val canonicalCommit = commitAction.transaction.copy(
            id = commitAction.broadcastId!!,
            outputs = commitAction.transaction.outputs.mapIndexed { index, output ->
                realBox(output.copy(transactionId = commitAction.broadcastId, outputIndex = index))
            },
        )
        assertTrue(indexer.apply(canonicalCommit))
        poolAvl.apply(canonicalCommit)
        vaultAvl.apply(canonicalCommit)
        backingStore.recordBlock(ChainBlock(canonicalCommit.id, "parent-100", canonicalCommit.height, listOf(canonicalCommit)), indexer.snapshot())
        assertEquals(ServiceOutboxState.CONFIRMED, executor.reconcile(commitAction).state)

        val noDealActionBox = realBox(RosenBox(
            "", manifest.actionScripts.getValue(manifest.noDealMergeActionNft), 1_000_000, 90,
            listOf(RosenToken(manifest.noDealMergeActionNft, 1)), emptyMap(), String.format("%064x", 102), 0,
        ))
        indexer.registerActionGenesis(noDealActionBox, manifest.noDealMergeActionNft)
        val advanceTx = ChainTransaction("height-461", 461, emptyList(), emptyList(), emptyList())
        indexer.apply(advanceTx)
        backingStore.recordBlock(ChainBlock("blk-461", "parent-461", 461, listOf(advanceTx)), indexer.snapshot())

        commitDone = true
        submitAllowedForCommit = false
        val daemon = buildDaemon(backingStore, indexer, FakeServiceOrchestrator(), planner)
        harnessRef = NoDealHarness(
            backingStore, indexer, daemon, terms.dealId.toHex(), singleFunding, node, poolAvl, vaultAvl, ::realBox,
            inMempool, submitFail = initialSubmitFail,
        )
        return harnessRef
    }

    private suspend fun createDisputeFinalizationHarness(initialSubmitFail: Boolean): DisputeHarness {
        val dlog = DLogProtocol.DLogProverInput(serviceOwner)
        val fundingAddress = Address.fromSigmaBoolean(dlog.publicImage(), NetworkType.MAINNET).toString()
        val poolId = "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45"
        val disputeToken = "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b"
        val operatorToken = "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c"
        val manifest = liveManifest(poolId, disputeToken, operatorToken, "ee".repeat(32), fundingAddress, listOf(
            "a727e720fce7d52dd6429db7d727de090a4bb0c3f0857c7c03c33416d5694df6",
            "0d4b5d8392f3626b88c1e25020b7776abe45a0178b5b704ae5ab3b49a44784d2",
            "4c4283962aa26ea330b6bac09b6b26ccbfa12a0c8948220719b56a4d7158a099",
            "357ee9bf0a67266524c3c353af56022003e5a725a99dbbddab8cc612262d5e07",
            "9fc987615a0deab32d0a2250c62c93dc6dd4fb02dfee5f8524aa52cfd3a54b03",
            "019a15e137f59cd3014b5442bd1a332393d408493e95f82addd36a0f2af5a776",
            "1a".repeat(32),
        ))
        val contracts = RosenRuntimeContracts(manifest, "mainnet")
        val fundingTree = SigmaBridge.p2pkTree(dlog.publicImage())
        val adapter = contracts.adapter(mapOf(
            SigmaBridge.blake2b256(fundingTree.bytes()).toHex() to fundingTree,
            ServiceTransactionSupport.minerFeeScriptHash to ServiceTransactionSupport.minerFeeTree,
        ))
        fun realBox(box: RosenBox): RosenBox = box.copy(id = adapter.box(box).id().toHex())

        val operatorKeys = (0 until 8).map { RosenSchnorr.publicKey(BigInteger.valueOf(1001L + it)) }
        val tracker = realBox(RosenBox(
            "", manifest.poolScriptHash, 10_000_000, 90,
            listOf(RosenToken(poolId, 1), RosenToken(disputeToken, 100_000_000)),
            mapOf(
                4 to BytesListValue(operatorKeys), 5 to TreeValue(SigmaBridge.avlDigest(SigmaBridge.avlEmptyInsertOnly(40, 32).tree())),
                6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000)), 7 to BytesValue(manifest.uiRecipientHash),
                8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
                9 to BytesListValue(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes())),
            ),
            "ab".repeat(32), 0,
        ))
        val collateral = "aa".repeat(32)
        val dealToken = "cc".repeat(32)
        val vault = realBox(RosenBox(
            "", manifest.vaultScriptHash, 100_000_000, 90,
            listOf(RosenToken(serviceVault, 1), RosenToken(collateral, 1_000_000), RosenToken(dealToken, 100)),
            mapOf(
                4 to GroupValue(RosenSchnorr.publicKey(serviceOwner)), 5 to TreeValue(manifest.vaultEmptyTree),
                6 to LongValue(0), 7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
            ),
            "bc".repeat(32), 0,
        ))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolId] = TrackedPool(tracker)
        indexer.vaults[serviceVault] = TrackedVault(vault)
        indexer.apply(ChainTransaction("init", 100, emptyList(), emptyList(), emptyList()))

        val terms = RosenDealTerms(
            serviceVault.hexToBytes(), 1, 1, ByteArray(32) { 1 },
            ByteArray(32) { 2 }, ByteArray(32) { 3 }, SigmaBridge.blake2b256(fundingTree.bytes()),
            1_000_000, 2, ByteArray(32) { 5 }, ByteArray(32) { 6 }, 950_000, 100,
            poolId.hexToBytes(), poolId.hexToBytes(), 100_000, 2_000_000,
        )
        val signature = RosenSchnorr.sign(serviceOwner, RosenProtocol.serviceMessage(terms.encode()))
        val store = InMemoryServiceStore()
        val dealId = terms.dealId.toHex()
        store.putDeal(DealRecord(
            dealId, "06".repeat(32), "07".repeat(32), "bot", terms.encode().toHex(), signature.toHex(),
            "source", "deposit", "receiving", "08".repeat(32), "09".repeat(65), 100, Long.MAX_VALUE / 2, fundingTree.bytes().toHex(),
        ))
        repeat(5) { index ->
            val secret = BigInteger.valueOf(1001L + index)
            val stamp = PreDealStamp(
                manifest.deploymentId.toHex(), poolId, serviceVault, "1", dealId, index,
                RosenSchnorr.sign(secret, RosenProtocol.preDealMessage(poolId.hexToBytes(), terms.dealId)).toHex(), (Long.MAX_VALUE / 2).toString(),
            )
            store.recordPreDealStamp(PreDealStampRecord("1$index".padStart(64, '0'), stamp))
        }
        val vaultAvl = VaultAvlRegistry(manifest)
        vaultAvl.rebuild(listOf(ChainTransaction("genesis", 1, emptyList(), emptyList(), listOf(vault.copy(registers = vault.registers + (6 to LongValue(-1)))))))
        val poolAvl = PoolAvlRegistry(manifest)
        poolAvl.rebuild(listOf(ChainTransaction("pool-genesis", 1, emptyList(), emptyList(), listOf(tracker.copy(
            tokens = listOf(tracker.tokens[0], tracker.tokens[1], RosenToken(operatorToken, 8)),
            registers = tracker.registers + (4 to BytesListValue(List(8) { ByteArray(0) })) + (6 to LongsValue(listOf(0, 5, 180, 50_000, 500_000_000))),
        )))))

        val setupFunding1 = realBox(RosenBox("", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "c1".repeat(32), 0))
        val setupFunding2 = realBox(RosenBox("", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "c2".repeat(32), 0))
        val singleFunding = realBox(RosenBox("", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "c3".repeat(32), 0))
        lateinit var harnessRef: DisputeHarness
        var setupPhase = true
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            when {
                path == "/transactions" -> {
                    val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
                    if (!setupPhase && harnessRef.submitFail) {
                        respond("node unavailable", HttpStatusCode.InternalServerError)
                    } else {
                        val id = Regex("\"id\":\"([0-9a-f]{64})\"").find(body)?.groupValues?.get(1)
                            ?: return@MockEngine respond("missing id", HttpStatusCode.BadRequest)
                        respond("\"$id\"", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
                    }
                }
                else -> respond("missing", HttpStatusCode.NotFound)
            }
        })
        val node = RosenErgoNode("http://node", client)
        val watchStore = InMemoryEvidenceWatchStore()
        val executor = AppkitServiceTransactionExecutor(store, contracts, "mainnet", fundingTree, node, serviceOwner, indexer)
        val evidence = EvidenceCoordinator(listOf(AlwaysCurrentConnector("monero", 1)), watchStore, manifest.disputeMinNanoErg)
        var setupFundingIndex = 0
        val planner = ServiceActionPlanner(
            store, indexer, poolAvl, vaultAvl,
            { _, excluded ->
                if (setupPhase) {
                    if (setupFundingIndex++ == 0) setupFunding1 else setupFunding2
                } else {
                    require(singleFunding.id !in excluded) { "single funding box is excluded" }
                    singleFunding
                }
            },
            executor, evidence, clockSeconds = { 100 },
        )

        // Commit deal at height 100.
        val commitAction = assertNotNull(planner.commitReady(dealId))
        val canonicalCommit = commitAction.transaction.copy(
            id = commitAction.broadcastId!!,
            outputs = commitAction.transaction.outputs.mapIndexed { index, output ->
                realBox(output.copy(transactionId = commitAction.broadcastId, outputIndex = index))
            },
        )
        assertTrue(indexer.apply(canonicalCommit))
        poolAvl.apply(canonicalCommit)
        vaultAvl.apply(canonicalCommit)
        store.recordBlock(ChainBlock(canonicalCommit.id, "parent-100", canonicalCommit.height, listOf(canonicalCommit)), indexer.snapshot())
        assertEquals(ServiceOutboxState.CONFIRMED, executor.reconcile(commitAction).state)

        // Register OpenDispute and SourceReport action boxes, advance to 221, and open source dispute.
        val openActionBox = realBox(RosenBox("", manifest.actionScripts.getValue(manifest.openDisputeActionNft), 1_000_000, 90, listOf(RosenToken(manifest.openDisputeActionNft, 1)), emptyMap(), String.format("%064x", 201), 0))
        val reportActionBox = realBox(RosenBox("", manifest.actionScripts.getValue(manifest.sourceReportActionNft), 1_000_000, 90, listOf(RosenToken(manifest.sourceReportActionNft, 1)), emptyMap(), String.format("%064x", 202), 0))
        indexer.registerActionGenesis(openActionBox, manifest.openDisputeActionNft)
        indexer.registerActionGenesis(reportActionBox, manifest.sourceReportActionNft)
        val adv221 = ChainTransaction("height-221", 221, emptyList(), emptyList(), emptyList())
        indexer.apply(adv221)
        store.recordBlock(ChainBlock("blk-221", "parent-221", 221, listOf(adv221)), indexer.snapshot())

        val openAction = planner.request(store.deal(dealId)!!, DealActionBody("OPEN_DISPUTE", reportKind = 0))
        assertEquals(ServiceOutboxState.BROADCAST, openAction.state, openAction.error)
        val canonicalOpen = openAction.transaction.copy(
            id = openAction.broadcastId!!,
            outputs = openAction.transaction.outputs.mapIndexed { index, output ->
                realBox(output.copy(transactionId = openAction.broadcastId, outputIndex = index))
            },
        )
        assertTrue(indexer.apply(canonicalOpen))
        poolAvl.apply(canonicalOpen)
        vaultAvl.apply(canonicalOpen)
        store.recordBlock(ChainBlock(canonicalOpen.id, "parent-221", canonicalOpen.height, listOf(canonicalOpen)), indexer.snapshot())
        assertEquals(ServiceOutboxState.CONFIRMED, executor.reconcile(openAction).state)

        // Add 5 votes for paidDigest directly on the pending dispute box and record current payment stamp.
        val paidDigest = "09".repeat(32)
        val pendingDispute = indexer.disputes.values.single { it.box.byteLists(7)[1].toHex() == dealId }.box
        val votedDispute = realBox(pendingDispute.copy(
            id = "",
            creationHeight = 226,
            registers = pendingDispute.registers + (8 to BytesListValue(List(5) { paidDigest.hexToBytes() } + List(3) { ByteArray(0) })),
            transactionId = "d5".repeat(32),
            outputIndex = 0,
        ))
        indexer.disputes.remove(pendingDispute.id)
        indexer.disputes[votedDispute.id] = TrackedDispute(votedDispute)
        val adv226 = ChainTransaction("height-226", 226, emptyList(), emptyList(), emptyList())
        indexer.apply(adv226)
        store.recordBlock(ChainBlock("blk-226", "parent-226", 226, listOf(adv226)), indexer.snapshot())
        store.recordPaymentStamp(PaymentStampRecord(
            "90".repeat(32),
            PaymentStamp(manifest.deploymentId.toHex(), poolId, dealId, 0, paidDigest, "222", 0, "00".repeat(65)),
        ))
        watchStore.register(p2pgate.rosen.evidence.EvidenceWatch(
            "monero", dealId, terms.encode(), "address", ByteArray(32) { 1 }, terms.sourceAsset, 0,
            terms.sourceAmount.toULong(), Long.MAX_VALUE / 2, 1,
            status = p2pgate.rosen.evidence.EvidenceWatchStatus.SIGNED, inclusionHeight = 1, inclusionBlockHash = "block", eventDigest = paidDigest,
        ))

        setupPhase = false
        val daemon = buildDaemon(store, indexer, FakeServiceOrchestrator(), planner)
        harnessRef = DisputeHarness(store, indexer, daemon, dealId, paidDigest, singleFunding, node, ::realBox, submitFail = initialSubmitFail)
        return harnessRef
    }

    private class AlwaysCurrentConnector(
        override val chainKey: String,
        override val wireChainId: Int,
    ) : EvidenceConnector {
        override suspend fun register(request: WatchRequest) = RegisterResult.Registered(request.encodedTerms.toHex())
        override suspend fun attest(request: EvidenceRequest) = error("unused")
        override suspend fun collect(request: EvidenceRequest) = error("unused")
        override suspend fun isCurrent(stamp: PaymentStamp): Boolean = true
        override suspend fun checkReorgs() = Unit
        override suspend fun health() = ConnectorHealth(mapOf(chainKey to true))
    }

    private fun buildDaemon(
        store: ServiceStore,
        indexer: RosenIndexer,
        orchestrator: ServiceOrchestrator,
        planner: ServiceActionPlanner,
    ): ServiceDaemon {
        val config = ServiceConfig(
            descriptorFile = File("descriptor.json"),
            ergoNodeUrl = "http://node",
            ergoNodeApiKey = null,
            jdbcUrl = "jdbc:postgresql://localhost/test",
            jdbcUser = "postgres",
            jdbcPassword = "secret",
            vaultIds = listOf(serviceVault),
            sourcePoolId = serviceSourcePool,
            destinationPoolId = serviceDestinationPool,
            ownerKeystoreFile = File("owner.json"),
            ownerKeystorePass = "pass",
            nostrKeystoreFile = File("nostr.json"),
            nostrKeystorePass = "pass",
            relayUrls = listOf("wss://relay-one"),
            httpHost = "127.0.0.1",
            httpPort = 9080,
            readToken = "r".repeat(32),
            writeToken = "w".repeat(32),
            quotePairs = serviceQuotePolicy().pairs,
            configuredDeposits = mapOf(1 to SERVICE_TEST_MONERO_ADDRESS),
            evidence = ServiceEvidenceSettings(
                connectors = setOf("monero", "ergo"),
                networks = mapOf("monero" to "mainnet", "ergo" to "mainnet"),
                confirmations = mapOf("monero" to 10, "ergo" to 10),
            ),
            chainStartHeight = 1,
            snapshotIntervalBlocks = 100,
            syncPollMs = 1_000,
            workPollMs = 1_000,
        )
        val gateway = object : ErgoChainGateway {
            override suspend fun fullHeight(): Int = indexer.snapshot().lastHeight
            override suspend fun headerIdAt(height: Int): String = "hdr-$height"
            override suspend fun blockAt(height: Int): ChainBlock = ChainBlock("hdr-$height", "hdr-${height - 1}", height, emptyList())
        }
        val synchronizer = ChainSynchronizer(indexer, store, gateway, 1, 100)
        val relay = object : RelayTransport {
            override val url = "wss://relay-one"
            override suspend fun publish(event: NostrEvent) = Unit
            override fun subscribe(kinds: Set<Int>) = emptyFlow<NostrEvent>()
        }
        val runtime = ServiceRuntimeState(1)
        val nostr = ServiceNostrWorker(
            listOf(relay), NostrGateway(listOf(relay)) { _, _ -> },
            BigInteger.valueOf(3000), serviceOwner, store, indexer, runtime,
            onPreDealReady = {}, onPaymentReady = { _, _, _, _ -> }, clockSeconds = { 100 },
        )
        return ServiceDaemon(config, store, indexer, synchronizer, runtime, nostr, orchestrator, planner, serviceQuotePolicy())
    }

    private fun dummyDeal(dealId: String, encodedTerms: String = "0102") = DealRecord(
        dealId, "06".repeat(32), "07".repeat(32), "bot", encodedTerms, "03".repeat(65),
        "source", "deposit", "receiving", "08".repeat(32), "09".repeat(65), 100, Long.MAX_VALUE / 2,
    )

    private fun dummyAction(
        id: String,
        dealId: String,
        type: ServiceActionType,
        state: ServiceOutboxState,
        reportKind: Int? = null,
        paidDigest: String? = null,
        createdAt: Long = 100,
        inputs: List<RosenBox> = emptyList(),
    ) = ServiceActionRecord(
        id, dealId, type, reportKind, paidDigest, state,
        ChainTransaction("tx-$id", 100, inputs, emptyList(), emptyList()),
        "hash-$id", 100, createdAt = createdAt, updatedAt = createdAt,
    )
}
