package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class RosenDisputeEndToEndSpec {
    @Test
    fun `source PAID dispute resumes direct destination settlement`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            val evidence = harness.payment(0, "91".repeat(32))
            openDispute(harness, 0, 1121)
            castVotes(harness, 0, evidence.stamps.first().eventDigest.hexToBytes(), 0..3, 1122)
            val premature = RosenTransactionFactory.finalizeDispute(
                harness.env.indexer, currentDispute(harness), evidence.stamps.first().eventDigest.hexToBytes(), "premature", 1126, harness.traceSink,
            )
            assertFalse(harness.env.verifyFinalize(premature))
            castVotes(harness, 0, evidence.stamps.first().eventDigest.hexToBytes(), 4..4, 1126)
            val duplicate = RosenTransactionFactory.vote(
                harness.env.indexer, currentDispute(harness), harness.env.indexer.pools.getValue(harness.env.sourceIdHex).permits.getValue(0),
                evidence.stamps.first().eventDigest.hexToBytes(), "duplicateVote", 1127, harness.traceSink,
            )
            assertFalse(harness.env.verifyVote(duplicate, 0))
            val wrongDigest = RosenTransactionFactory.finalizeDispute(
                harness.env.indexer, currentDispute(harness), ByteArray(32) { 99 }, "wrongDigest", 1128, harness.traceSink,
            )
            assertFalse(harness.env.verifyFinalize(wrongDigest))
            val finalized = finalize(harness, evidence.stamps.first().eventDigest.hexToBytes(), 1130)
            val report = RosenTransactionFactory.sourceDisputeReport(
                harness.env.indexer, harness.currentDeal(), finalized, harness.env.feeInput(), "sourceDisputeReport", 1131, harness.traceSink,
            )
            assertTrue(harness.env.verifySourceDisputeReport(report))
            assertTrue(harness.env.indexer.apply(report))
            assertTrue(harness.env.indexer.disputes.isEmpty())
            assertEquals(1L, harness.currentDeal().longs(7)[3])

            val destination = harness.payment(1, "92".repeat(32), reportHeight = 1128, currentHeight = 1128)
            val merge = RosenTransactionFactory.serviceMerge(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), destination.stamps.first().eventDigest.hexToBytes(),
                1128, destination.quorum, "serviceMerge", 1132, harness.traceSink,
            )
            assertTrue(harness.env.verifyServiceMerge(merge))
            assertTrue(harness.env.indexer.apply(merge))
            assertTrace(harness, "commit", "sourceDisputeReport", "serviceMerge")
        }
    }

    @Test
    fun `destination PAID dispute settles through dispute merge`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            directSourceReport(harness, "93".repeat(32))
            val destination = harness.payment(1, "94".repeat(32))
            openDispute(harness, 1, 1002)
            castVotes(harness, 1, destination.stamps.first().eventDigest.hexToBytes(), 0..4, 1003)
            val finalized = finalize(harness, destination.stamps.first().eventDigest.hexToBytes(), 1010)
            val merge = RosenTransactionFactory.serviceMergeDispute(
                harness.env.indexer, harness.currentDeal(), finalized, harness.env.feeInput(), "serviceMergeDispute", 1011, harness.traceSink,
            )
            assertTrue(harness.env.verifyServiceMerge(merge))
            assertTrue(harness.env.verifyAction(harness.env.disputeTree(), 4, merge, byteVars = setOf(0, 1)))
            assertTrue(harness.env.indexer.apply(merge))
            assertTrue(harness.env.indexer.deals.isEmpty() && harness.env.indexer.disputes.isEmpty())
            assertTrace(harness, "commit", "sourceReport", "serviceMergeDispute")
        }
    }

    @Test
    fun `source NOT_PAID dispute returns the whole reservation`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            openDispute(harness, 0, 1121)
            val finalized = finalize(harness, null, 1302)
            val noDeal = RosenTransactionFactory.noDealMerge(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), "noDealDispute", 1361, finalized, harness.traceSink,
            )
            assertTrue(harness.env.verifyAction(harness.env.noDealTree(), 2, noDeal, byteVars = setOf(0, 1)))
            assertTrue(harness.env.verifyAction(harness.env.disputeTree(), 4, noDeal, byteVars = setOf(0, 1)))
            assertTrue(harness.env.indexer.apply(noDeal))
            assertTrue(harness.env.indexer.deals.isEmpty() && harness.env.indexer.disputes.isEmpty())
            assertEquals(100_000L, harness.env.indexer.vaults.values.single().box.longs(8)[0])
            assertTrace(harness, "commit", "noDealDispute")
        }
    }

    @Test
    fun `destination NOT_PAID dispute pays the backup recipient`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            directSourceReport(harness, "95".repeat(32))
            openDispute(harness, 1, 1002)
            val finalized = finalize(harness, null, 1183)
            val payout = RosenTransactionFactory.userPayout(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), "payoutDispute", 1184, finalized, harness.traceSink,
            )
            assertTrue(harness.env.verifyAction(harness.env.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
            assertTrue(harness.env.verifyAction(harness.env.disputeTree(), 4, payout, byteVars = setOf(0, 1)))
            assertTrue(harness.env.indexer.apply(payout))
            assertTrue(harness.env.indexer.deals.isEmpty() && harness.env.indexer.disputes.isEmpty())
            assertTrace(harness, "commit", "sourceReport", "payoutDispute")
        }
    }

    @Test
    fun `timeout exits and delayed burn complete without direct payment reports`() = runBlocking {
        RosenEndToEndHarness().use { noDealHarness ->
            noDealHarness.start()
            noDealHarness.commit()
            val noDeal = RosenTransactionFactory.noDealMerge(
                noDealHarness.env.indexer, noDealHarness.currentDeal(), noDealHarness.env.feeInput(), "noDealTimeout", 1361, traceSink = noDealHarness.traceSink,
            )
            assertTrue(noDealHarness.env.verifyAction(noDealHarness.env.noDealTree(), 2, noDeal, byteVars = setOf(0, 1)))
            assertTrue(noDealHarness.env.indexer.apply(noDeal))
            assertTrace(noDealHarness, "commit", "noDealTimeout")
        }
        RosenEndToEndHarness().use { payoutHarness ->
            payoutHarness.start()
            payoutHarness.commit()
            directSourceReport(payoutHarness, "96".repeat(32))
            val payout = RosenTransactionFactory.userPayout(
                payoutHarness.env.indexer, payoutHarness.currentDeal(), payoutHarness.env.feeInput(), "payoutTimeout", 1181, traceSink = payoutHarness.traceSink,
            )
            assertTrue(payoutHarness.env.verifyAction(payoutHarness.env.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
            assertTrue(payoutHarness.env.indexer.apply(payout))
            assertTrace(payoutHarness, "commit", "sourceReport", "payoutTimeout")
        }
        RosenEndToEndHarness().use { burnHarness ->
            burnHarness.start()
            burnHarness.commit()
            val opened = openDispute(burnHarness, 0, 1121)
            val burn = RosenTransactionFactory.burnDispute(
                burnHarness.env.indexer, opened.outputs[2], burnHarness.env.feeInput().copy(tokens = emptyList()), "burn", 789522, burnHarness.traceSink,
            )
            assertTrue(burnHarness.env.verifyAction(burnHarness.env.disputeTree(), 0, burn, byteVars = setOf(0)))
            assertTrue(burnHarness.env.indexer.apply(burn))
            assertTrue(burnHarness.env.indexer.disputes.isEmpty())
            assertTrace(burnHarness, "commit", "burn")
        }
    }

    @Test
    fun `pool top-up uses real tracked state`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        env.installPermits()
        val topUp = RosenTransactionFactory.topUpPool(env.indexer, env.indexer.pools.getValue(env.sourceIdHex), env.feeInput(), 1_000_000, "topUp", 1000)
        assertTrue(env.verifyAction(env.poolTree(), 0, topUp, byteVars = setOf(0)))
        assertTrue(env.verifyAction(env.topUpTree(), 2, topUp, byteVars = setOf(0, 12)))
        assertTrue(env.indexer.apply(topUp))
    }

    private suspend fun directSourceReport(harness: RosenEndToEndHarness, txid: String) {
        val source = harness.payment(0, txid)
        val report = harness.env.withRealBoxIds(RosenTransactionFactory.sourceReport(
            harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), source.stamps.first().eventDigest.hexToBytes(),
            1000, source.quorum, "sourceReport", 1001, harness.traceSink,
        ))
        assertTrue(harness.env.verifyAction(harness.env.sourceTree(), 2, report, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertTrue(harness.env.indexer.apply(report))
    }

    private fun openDispute(harness: RosenEndToEndHarness, kind: Int, height: Int): ChainTransaction {
        val (tree, proof) = harness.env.disputeTreeUpdate(harness.currentDeal())
        val transaction = harness.env.withRealBoxIds(RosenTransactionFactory.openDispute(
            harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), kind, tree, proof, 0, "openDispute:$kind", height, harness.traceSink,
        ))
        assertTrue(harness.env.verifyOpenDispute(transaction))
        assertTrue(harness.env.indexer.apply(transaction))
        return transaction
    }

    private fun castVotes(harness: RosenEndToEndHarness, kind: Int, digest: ByteArray, indices: IntRange, firstHeight: Int) {
        val poolId = if (kind == 0) harness.env.sourcePoolIdBytes() else harness.env.destinationPoolIdBytes()
        if (harness.env.indexer.pools.getValue(poolId.toHex()).permits.isEmpty()) harness.env.installPermits(poolId)
        indices.forEach { index ->
            val pool = harness.env.indexer.pools.getValue(poolId.toHex())
            val vote = harness.env.withRealBoxIds(RosenTransactionFactory.vote(
                harness.env.indexer, currentDispute(harness), pool.permits.getValue(index), digest,
                "vote:$kind:$index", firstHeight + index, harness.traceSink,
            ))
            assertTrue(harness.env.verifyVote(vote, index))
            assertTrue(harness.env.indexer.apply(vote))
        }
    }

    private fun finalize(harness: RosenEndToEndHarness, digest: ByteArray?, height: Int): RosenBox {
        val finalized = harness.env.withRealBoxIds(RosenTransactionFactory.finalizeDispute(harness.env.indexer, currentDispute(harness), digest, "finalize", height, harness.traceSink))
        assertTrue(harness.env.verifyFinalize(finalized))
        assertTrue(harness.env.indexer.apply(finalized))
        return finalized.outputs[0]
    }

    private fun currentDispute(harness: RosenEndToEndHarness): RosenBox = harness.env.indexer.disputes.values.single().box

    private fun assertTrace(harness: RosenEndToEndHarness, vararg transactions: String) {
        val flow = assertNotNull(harness.traceStore.load(harness.traceId))
        val actual = flow.messages.keys.filter { it.messageType == "ErgoTransaction" }.map { it.protocolObjectId }.toSet()
        assertTrue(actual.containsAll(transactions.toSet()), "missing chain traces in $actual")
        assertTrue(flow.messages.keys.all { it.traceId == harness.traceId })
    }
}
