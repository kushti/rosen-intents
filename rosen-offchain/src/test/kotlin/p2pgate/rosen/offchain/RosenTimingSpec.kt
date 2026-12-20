package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class RosenTimingSpec {
    @Test
    fun `descriptor defaults and five-block profile are validated`() {
        val descriptor = exampleRosenCanaryDescriptor()
        val encoded = Json.encodeToJsonElement(RosenCanaryDescriptor.serializer(), descriptor).jsonObject
        val manifest = encoded.getValue("manifest").jsonObject
        val withoutTiming = encoded + ("manifest" to JsonObject(manifest - "timing"))
        val decoded = Json.decodeFromString(RosenCanaryDescriptor.serializer(), JsonObject(withoutTiming).toString())

        assertEquals(RosenTiming.DEFAULT, decoded.deploymentManifest().timing)
        assertEquals(RosenTiming.DEFAULT, descriptor.deploymentManifest().timing)
        assertEquals(RosenTiming.FIVE_BLOCK_CANARY, RosenTiming.named("five-block"))
        assertEquals(RosenTiming.DEFAULT, RosenTiming.named(null))
        assertEquals(180L, RosenTiming.FIVE_BLOCK_CANARY.votingPeriod)
        assertTrue(RosenTiming.FIVE_BLOCK_CANARY.compilerConstants().filterKeys { it != "VOTING_PERIOD" }.values.all {
            (it as p2pgate.contracts.ConstValue.LongNum).value == 5L
        })
    }

    @Test
    fun `five-block source dispute and no-deal boundaries agree with indexer`() {
        val openEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val openDeal = openEnv.deal(status = 0)
        openEnv.indexer.deals[openDeal.id] = TrackedDeal(openDeal)
        val (tree, proof) = openEnv.disputeTreeUpdate(openDeal)
        val early = RosenTransactionFactory.openDispute(openEnv.indexer, openDeal, openEnv.feeInput(), 0, tree, proof, 0, "early", 804)
        val opened = RosenTransactionFactory.openDispute(openEnv.indexer, openDeal, openEnv.feeInput(), 0, tree, proof, 0, "opened", 805)
        val late = RosenTransactionFactory.openDispute(openEnv.indexer, openDeal, openEnv.feeInput(), 0, tree, proof, 0, "late", 806)
        assertFalse(openEnv.verifyOpenDispute(early))
        assertTrue(openEnv.verifyOpenDispute(opened))
        assertFalse(openEnv.verifyOpenDispute(late))
        assertTrue(openEnv.indexer.apply(opened))
        assertEquals(985L, openEnv.indexer.disputes.values.single().box.longs(6)[1])

        val noDealEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = noDealEnv.deal(status = 0)
        noDealEnv.indexer.deals[deal.id] = TrackedDeal(deal)
        val premature = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, deal, noDealEnv.feeInput(), "premature", 805)
        val refund = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, deal, noDealEnv.feeInput(), "refund", 806)
        assertFalse(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, premature, byteVars = setOf(0, 1)))
        assertTrue(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, refund, byteVars = setOf(0, 1)))
        assertTrue(noDealEnv.indexer.apply(refund))
    }

    @Test
    fun `five-block direct report age and service deadline are enforced`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = env.deal(status = 0)
        val digest = ByteArray(32) { 9 }
        val quorum = env.quorum(RosenProtocol.paymentMessage(env.sourcePoolIdBytes(), deal.bytes(4), 0, digest, 1000))
        val source = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 1000, quorum, "source", 1005)
        val stale = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 1000, quorum, "stale", 1006)
        assertTrue(env.verifyAction(env.sourceTree(), 2, source, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertFalse(env.verifyAction(env.sourceTree(), 2, stale, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertEquals(1005L, source.outputs[0].longs(7)[4])

        val paid = deal.copy(registers = deal.registers + (7 to LongsValue(deal.longs(7).toMutableList().also {
            it[3] = 1
            it[4] = 1005
        })))
        val earlyPayout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "earlyPayout", 1005)
        val payout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "payout", 1006)
        assertFalse(env.verifyAction(env.payoutTree(), 2, earlyPayout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(env.verifyAction(env.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
    }

    @Test
    fun `standard voting and five-block burn boundaries are enforced`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val opened = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "opened", 805)
        assertTrue(env.indexer.apply(opened))
        env.installPermits()
        val pending = env.indexer.disputes.values.single().box
        val permit = env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(0)
        val digest = ByteArray(32) { 7 }
        val vote = RosenTransactionFactory.vote(env.indexer, pending, permit, digest, "vote", 985)
        val lateVote = RosenTransactionFactory.vote(env.indexer, pending, permit, digest, "lateVote", 986)
        assertTrue(env.verifyVote(vote, 0))
        assertFalse(env.verifyVote(lateVote, 0))

        val earlyFinal = RosenTransactionFactory.finalizeDispute(env.indexer, pending, null, "earlyFinal", 985)
        val finalized = RosenTransactionFactory.finalizeDispute(env.indexer, pending, null, "finalized", 986)
        assertFalse(env.verifyFinalize(earlyFinal))
        assertTrue(env.verifyFinalize(finalized))

        val earlyBurn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "earlyBurn", 810)
        val burn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "burn", 811)
        assertFalse(env.verifyAction(env.disputeTree(), 0, earlyBurn, byteVars = setOf(0)))
        assertTrue(env.verifyAction(env.disputeTree(), 0, burn, byteVars = setOf(0)))
        assertTrue(env.indexer.apply(burn))
    }
}
