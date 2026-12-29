package p2pgate.rosen.monitor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.RosenTransactionFactory

class MonitorProjectionTest {
    @Test
    fun `direct settlement retains redacted terms history and statistics`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.sourceReport()
        fixture.serviceMerge()

        val deal = assertNotNull(fixture.store.allDeals().singleOrNull())
        assertEquals(MonitorDealState.SETTLED, deal.state)
        assertNull(deal.currentBoxId)
        assertEquals("100000", deal.sourceAmount)
        assertEquals("95000", deal.minimumReceiveAmount)
        assertEquals(listOf("COMMIT", "SOURCE_REPORT", "SERVICE_MERGE"), fixture.store.allEvents().filter { it.dealId == deal.dealId }.map { it.type })
        assertEquals(1, fixture.store.serviceStats().single().settledDeals)
        assertEquals("100000", fixture.store.assetStats().single().committedSourceAmount)
        assertFalse(fixture.store.dealDetails(deal.dealId)!!.toString().contains("sourceAddress"))
    }

    @Test
    fun `refund and user payout remain terminal after rollback recovery`() {
        val refunded = MonitorFixture()
        refunded.bootstrap()
        refunded.commit()
        refunded.noDealMerge()
        assertEquals(MonitorDealState.REFUNDED, refunded.store.allDeals().single().state)
        refunded.rollback(21)
        assertEquals(MonitorDealState.ACTIVE, refunded.store.allDeals().single().state)
        assertEquals(1, refunded.store.allEvents().count { it.type == "COMMIT" })
        assertEquals(0, refunded.store.allEvents().count { it.type == "NO_DEAL_MERGE" })

        val paidOut = MonitorFixture()
        paidOut.bootstrap()
        paidOut.commit()
        paidOut.sourceReport()
        paidOut.userPayout()
        assertEquals(MonitorDealState.PAID_OUT, paidOut.store.allDeals().single().state)
        assertFalse(paidOut.store.allIssues().any { it.rule == "DESTINATION_TIMEOUT_ACTION" && it.active })
    }

    @Test
    fun `dispute votes finalization and consumption are projected`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141)
        fixture.vote(5, 142)
        fixture.finalize(paid = true, 150)
        val dispute = fixture.store.allDisputes().single()
        assertEquals(5, dispute.votes.size)
        assertEquals(1, dispute.result)
        assertEquals(150L, dispute.finalizedHeight)
        fixture.sourceDisputeReport(151)
        assertNull(fixture.store.allDisputes().single().currentBoxId)
        assertEquals(151L, fixture.store.allDisputes().single().consumedHeight)
        assertEquals(MonitorDealState.USER_PAID, fixture.store.allDeals().single().state)
        assertTrue(fixture.store.dealDetails(fixture.store.allDeals().single().dealId)!!.events.any { it.type == "SOURCE_DISPUTE_REPORT" })
    }

    @Test
    fun `paid and unpaid destination disputes reach canonical terminal outcomes`() {
        val settled = MonitorFixture()
        settled.bootstrap()
        settled.commit()
        settled.sourceReport()
        settled.openDispute(1, 1021)
        settled.vote(5, 1022)
        settled.finalize(paid = true, 1030)
        settled.serviceMergeDispute(1031)
        assertEquals(MonitorDealState.SETTLED, settled.store.allDeals().single().state)
        assertNull(settled.store.allDisputes().single().currentBoxId)

        val paidOut = MonitorFixture()
        paidOut.bootstrap()
        paidOut.commit()
        paidOut.sourceReport()
        paidOut.openDispute(1, 1021)
        paidOut.finalize(paid = false, 1202)
        paidOut.userPayout(1203, withDispute = true)
        assertEquals(MonitorDealState.PAID_OUT, paidOut.store.allDeals().single().state)
        assertEquals(1203L, paidOut.store.allDisputes().single().consumedHeight)
    }

    @Test
    fun `unpaid source dispute is consumed by refund`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141)
        fixture.finalize(paid = false, 322)
        fixture.noDealMerge(382, withDispute = true)
        assertEquals(MonitorDealState.REFUNDED, fixture.store.allDeals().single().state)
        assertNull(fixture.store.allDisputes().single().currentBoxId)
        assertTrue(fixture.store.allEvents().any { it.type == "NO_DEAL_MERGE" })
    }

    @Test
    fun `withdrawal risks and rejected tracked spends become critical issues`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.announceWithdrawal(30)
        assertTrue(fixture.store.allIssues().any { it.rule == "WITHDRAWAL_WITH_OPEN_DEALS" && it.active })
        fixture.completeWithdrawal(5071)
        assertTrue(fixture.store.allIssues().any { it.rule == "STRANDED_DEALS_AFTER_WITHDRAWAL" && it.active })
        assertEquals(listOf("ANNOUNCE_WITHDRAWAL", "COMPLETE_WITHDRAWAL"), fixture.store.allEvents().filter { it.objectId == fixture.vaultId }.map { it.type })

        val rejected = MonitorFixture()
        rejected.bootstrap()
        val announcement = RosenTransactionFactory.announceWithdrawal(rejected.indexer, rejected.vaultId, "bad-withdrawal", 30)
        val malformed = announcement.copy(outputs = listOf(announcement.outputs[0].copy(value = announcement.outputs[0].value - 1)))
        rejected.reject(malformed)
        assertTrue(rejected.store.allIssues().any { it.rule == "UNRECOGNIZED_TRACKED_SPEND" && it.active })
    }

    @Test
    fun `commit and withdrawal are projected when the vault is not the first input`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        val vaultSecond = { tx: ChainTransaction ->
            val other = RosenBox("other-${tx.id}", "other", 1_000_000, tx.height, emptyList(), emptyMap())
            tx.copy(
                inputs = listOf(other) + tx.inputs,
                context = mapOf(1 to tx.context.getValue(0)),
                signatureLists = tx.signatureLists.mapKeys { 1 },
            )
        }
        fixture.commit(change = vaultSecond)
        assertEquals(MonitorDealState.ACTIVE, fixture.store.allDeals().single().state)
        fixture.announceWithdrawal(30, vaultSecond)
        fixture.completeWithdrawal(5071, vaultSecond)
        assertEquals(listOf("COMMIT", "ANNOUNCE_WITHDRAWAL", "COMPLETE_WITHDRAWAL"), fixture.store.allEvents().map { it.type }.filter { it != "ADMIT_OPERATOR" })
    }

    @Test
    fun `transactions without tracked inputs raise no event or issue`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141)
        val events = fixture.store.allEvents()
        fixture.transfer(142)
        assertEquals(events, fixture.store.allEvents())
        assertFalse(fixture.store.allIssues().any { it.rule == "UNRECOGNIZED_TRACKED_SPEND" })
    }

    @Test
    fun `rejected spends name the spent object`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141)
        val dispute = fixture.store.allDisputes().single()
        fixture.transfer(142, fixture.indexer.actions.values.single { it.token(0).id == fixture.manifest.userPayoutActionNft })
        fixture.transfer(143, fixture.indexer.pools.getValue(fixture.poolId).permits.getValue(3))
        fixture.transfer(144, fixture.indexer.pools.getValue(fixture.poolId).box)
        fixture.transfer(145, fixture.indexer.vaults.getValue(fixture.vaultId).box)
        fixture.transfer(146, fixture.indexer.disputes.values.single().box)
        fixture.transfer(147, fixture.deal())
        assertEquals(
            listOf(
                null to fixture.manifest.userPayoutActionNft, null to fixture.poolId, null to fixture.poolId, null to fixture.vaultId,
                dispute.dealId to dispute.originId, dispute.dealId to dispute.dealId,
            ),
            fixture.store.allEvents().filter { it.type == "UNRECOGNIZED_TRACKED_SPEND" }.map { it.dealId to it.objectId },
        )
    }

    @Test
    fun `events follow the spent deal when several deals are open`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        val first = fixture.store.allDeals().single().dealId
        val secondVault = "f1".repeat(32)
        fixture.addVault(secondVault, 22)
        fixture.commit(height = 23, sourceVaultId = secondVault)
        val second = fixture.store.allDeals().single { it.dealId != first }.dealId
        fixture.sourceReport(fixture.deal(second))
        fixture.serviceMerge(fixture.deal(second))

        assertEquals(MonitorDealState.SETTLED, fixture.store.deal(second)?.state)
        assertEquals(listOf("COMMIT", "SOURCE_REPORT", "SERVICE_MERGE"), fixture.store.dealDetails(second)?.events?.map { it.type })
        assertEquals(MonitorDealState.ACTIVE, fixture.store.deal(first)?.state)
        assertNotNull(fixture.store.deal(first)?.currentBoxId)
        assertEquals(listOf("COMMIT"), fixture.store.dealDetails(first)?.events?.map { it.type })
    }

    @Test
    fun `dispute event reads the kind on the action input`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141) { it.copy(context = mapOf(0 to mapOf(0 to byteArrayOf(13)), 2 to it.variables(2))) }
        assertEquals("0", fixture.store.allEvents().single { it.type == "OPEN_DISPUTE" }.details["kind"])
        assertEquals(1, fixture.store.allDisputes().size)
    }

    @Test
    fun `other protocol transactions are not dispute events`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.openDispute(0, 141)
        val secondVault = "f1".repeat(32)
        fixture.addVault(secondVault, 142)
        fixture.commit(height = 143, sourceVaultId = secondVault)
        assertEquals(listOf("COMMIT", "OPEN_DISPUTE", "COMMIT"), fixture.store.allEvents().filter { it.dealId != null }.map { it.type })
    }

    @Test
    fun `statistics cover shared service vaults and multiple asset pairs`() {
        val fixture = MonitorFixture()
        fixture.bootstrap()
        fixture.commit()
        fixture.sourceReport()
        fixture.serviceMerge()
        val secondVault = "f1".repeat(32)
        fixture.addVault(secondVault, 1221)
        fixture.commit(
            height = 1222, sourceVaultId = secondVault, sourceChain = 3, sourceAsset = ByteArray(32) { 31 },
            sourceAmount = 200_000, destinationChain = 4, destinationAsset = ByteArray(32) { 32 }, minimumReceiveAmount = 180_000,
        )

        val service = fixture.store.serviceStats(mapOf(fixture.store.allVaults().first().serviceId to "shared-service")).single()
        assertEquals("shared-service", service.displayName)
        assertEquals(2, service.vaults)
        assertEquals(1, service.activeDeals)
        assertEquals(1, service.settledDeals)
        assertEquals(2, fixture.store.assetStats().size)
        val filtered = fixture.store.listDeals(MonitorDealFilter(sourceChain = 3))
        assertEquals("200000", filtered.items.single().sourceAmount)
        assertEquals(2, fixture.store.allVaults().count { it.serviceId == service.serviceId })
    }

    @Test
    fun `timeout and capacity issues use exact boundaries and resolve`() {
        val manifest = testMonitorManifest()
        val deal = MonitoredDeal(
            manifest.deploymentId.toHex(), "01".repeat(32), "02".repeat(32), "03".repeat(66), 0,
            1, "04".repeat(32), "100", 2, "05".repeat(32), "90", "06".repeat(32), "10000",
            "07".repeat(32), "07".repeat(32), "07".repeat(32), 1, 10, "commit-tx", 360, MonitorDealState.ACTIVE, "box", null, lastHeight = 10,
        )
        assertEquals(0, MonitorIssueRules.evaluate(manifest, listOf(deal), emptyList(), emptyList(), emptyList(), emptyList(), 360).size)
        val issues = MonitorIssueRules.evaluate(manifest, listOf(deal), emptyList(), emptyList(), emptyList(), emptyList(), 361)
        assertEquals("SOURCE_TIMEOUT_ACTION", issues.single().rule)
        assertEquals("NO_DEAL_MERGE", issues.single().recommendedAction)
    }
}
