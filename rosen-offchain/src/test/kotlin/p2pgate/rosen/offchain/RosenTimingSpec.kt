package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import p2pgate.contracts.ConstValue

class RosenTimingSpec {
    @Test
    fun `descriptor defaults fixed timing validation and grace profile`() {
        val descriptor = exampleRosenCanaryDescriptor()
        val encoded = Json.encodeToJsonElement(RosenCanaryDescriptor.serializer(), descriptor).jsonObject
        val manifest = encoded.getValue("manifest").jsonObject
        val withoutTiming = encoded + ("manifest" to JsonObject(manifest - "timing"))
        val decoded = Json.decodeFromString(RosenCanaryDescriptor.serializer(), JsonObject(withoutTiming).toString())

        assertEquals(RosenTiming.DEFAULT, decoded.deploymentManifest().timing)
        assertEquals(RosenTiming.DEFAULT, descriptor.deploymentManifest().timing)
        assertEquals(RosenTiming.FIVE_BLOCK_CANARY, RosenTiming.named("five-block"))
        assertEquals(RosenTiming.DEFAULT, RosenTiming.named(null))
        assertEquals(5L, RosenTiming.FIVE_BLOCK_CANARY.withdrawalCommitGrace)
        assertEquals(RosenContractTiming.SOURCE_DISPUTE_OPEN_DELAY, RosenTiming.FIVE_BLOCK_CANARY.sourceDisputeOpenDelay)
        assertEquals(RosenContractTiming.SOURCE_TIMEOUT, RosenTiming.FIVE_BLOCK_CANARY.sourceTimeout)
        assertEquals(RosenContractTiming.SERVICE_TIMEOUT, RosenTiming.FIVE_BLOCK_CANARY.serviceTimeout)
        assertEquals(RosenContractTiming.VOTING_PERIOD, RosenTiming.FIVE_BLOCK_CANARY.votingPeriod)
        assertEquals(RosenContractTiming.REPORT_MAX_AGE, RosenTiming.FIVE_BLOCK_CANARY.reportMaxAge)
        assertEquals(RosenContractTiming.DISPUTE_BURN_DELAY, RosenTiming.FIVE_BLOCK_CANARY.disputeBurnDelay)
        assertEquals(
            setOf(
                "SOURCE_DISPUTE_OPEN_DELAY", "SOURCE_TIMEOUT", "SERVICE_TIMEOUT", "VOTING_PERIOD",
                "REPORT_MAX_AGE", "DISPUTE_BURN_DELAY", "WITHDRAWAL_DELAY", "WITHDRAWAL_COMMIT_GRACE",
            ),
            RosenTiming.FIVE_BLOCK_CANARY.compilerConstants().keys,
        )
        assertEquals(RosenTiming.FIVE_BLOCK_PROTOCOL_CANARY, RosenTiming.named("five-block-protocol"))
        assertTrue(RosenTiming.FIVE_BLOCK_PROTOCOL_CANARY.compilerConstants().values.all { (it as ConstValue.LongNum).value == 5L })

        val invalidProfiles = listOf<() -> RosenTiming>(
            { RosenTiming(sourceDisputeOpenDelay = 0) },
            { RosenTiming(sourceTimeout = 0) },
            { RosenTiming(sourceDisputeOpenDelay = 10, sourceTimeout = 5) },
            { RosenTiming(serviceTimeout = 0) },
            { RosenTiming(votingPeriod = 0) },
            { RosenTiming(reportMaxAge = 0) },
            { RosenTiming(disputeBurnDelay = 0) },
            { RosenTiming(withdrawalDelay = 0) },
        )
        invalidProfiles.forEach { create -> assertFailsWith<IllegalArgumentException> { create() } }
    }

    @Test
    fun `source dispute window and no-deal boundaries match contracts and indexer`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val openDeal = env.deal(status = 0)
        env.indexer.deals[openDeal.id] = TrackedDeal(openDeal)
        val (tree, proof) = env.disputeTreeUpdate(openDeal)
        fun open(height: Int) =
            RosenTransactionFactory.openDispute(env.indexer, openDeal, env.feeInput(), 0, tree, proof, 0, "open$height", height)

        val early = open(919)
        val first = open(920)
        val last = open(1160)
        val late = open(1161)
        assertFalse(env.verifyOpenDispute(early))
        assertTrue(env.verifyOpenDispute(first))
        assertTrue(env.verifyOpenDispute(last))
        assertFalse(env.verifyOpenDispute(late))
        assertTrue(env.indexer.apply(first))

        val earlyEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val earlyDeal = earlyEnv.deal(status = 0)
        earlyEnv.indexer.deals[earlyDeal.id] = TrackedDeal(earlyDeal)
        val (earlyTree, earlyProof) = earlyEnv.disputeTreeUpdate(earlyDeal)
        val indexedEarly = RosenTransactionFactory.openDispute(earlyEnv.indexer, earlyDeal, earlyEnv.feeInput(), 0, earlyTree, earlyProof, 0, "indexedEarly", 919)
        assertFalse(earlyEnv.indexer.apply(indexedEarly))

        val noDealEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = noDealEnv.deal(status = 0)
        noDealEnv.indexer.deals[deal.id] = TrackedDeal(deal)
        val premature = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, deal, noDealEnv.feeInput(), "premature", 1160)
        val refund = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, deal, noDealEnv.feeInput(), "refund", 1161)
        assertFalse(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, premature, byteVars = setOf(0, 1)))
        assertTrue(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, refund, byteVars = setOf(0, 1)))
        val refundEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val refundDeal = refundEnv.deal(status = 0)
        refundEnv.indexer.deals[refundDeal.id] = TrackedDeal(refundDeal)
        val indexedRefund = RosenTransactionFactory.noDealMerge(refundEnv.indexer, refundDeal, refundEnv.feeInput(), "indexedRefund", 1161)
        assertTrue(refundEnv.indexer.apply(indexedRefund))
        assertFalse(noDealEnv.indexer.apply(premature))
    }

    @Test
    fun `five block protocol profile changes hashes and enforces short windows`() {
        val timing = RosenTiming.FIVE_BLOCK_PROTOCOL_CANARY
        val env = RosenFactoryContractSpec().FactoryEnvironment(timing)
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        fun open(height: Int) = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "open$height", height)

        assertFalse(env.verifyOpenDispute(open(804)))
        assertTrue(env.verifyOpenDispute(open(805)))
        assertFalse(env.verifyOpenDispute(open(806)))
        val premature = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "premature", 805)
        val refund = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "refund", 806)
        assertFalse(env.verifyAction(env.noDealTree(), 2, premature, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.noDealTree(), 2, refund, byteVars = setOf(0, 1)))
        assertTrue(env.indexer.apply(refund))

        val defaultEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.DEFAULT)
        val defaultHash = p2pgate.contracts.SigmaBridge.blake2b256(defaultEnv.vaultTree().bytes()).toHex()
        val profileHash = p2pgate.contracts.SigmaBridge.blake2b256(env.vaultTree().bytes()).toHex()
        assertTrue(defaultHash != profileHash)
        assertEquals(5L, env.indexer.manifest.timing.votingPeriod)
        assertEquals(5L, env.indexer.pools.getValue(env.sourceIdHex).box.longs(6)[2])
    }

    @Test
    fun `withdrawal commit grace is enforced by contract factory and indexer`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val vaultId = env.vaultIdBytes().toHex()
        val announcement = RosenTransactionFactory.announceWithdrawal(env.indexer, vaultId, "graceAnnounce", 1000)
        assertTrue(env.verifyAction(env.vaultTree(), 0, announcement, byteVars = setOf(0), secrets = listOf(env.ownerSecret())))
        assertTrue(env.indexer.apply(announcement))

        val terms = RosenDealTerms(
            env.vaultIdBytes(), 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        val quorum = env.quorum(RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId))
        val signature = RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(terms.encode()))
        val (tree, proof) = env.commitTreeUpdate(terms)
        val last = RosenTransactionFactory.commit(env.indexer, terms, signature, quorum, tree, proof, "lastGraceCommit", 1005)
        assertTrue(env.verifyAction(env.vaultTree(), 0, last, byteVars = setOf(0, 7)))
        val late = last.copy(id = "lateGraceCommit", height = 1006)
        assertFalse(env.verifyAction(env.vaultTree(), 0, late, byteVars = setOf(0, 7)))
        assertFailsWith<IllegalArgumentException> {
            RosenTransactionFactory.commit(env.indexer, terms, signature, quorum, tree, proof, "rejectedGraceCommit", 1006)
        }

        val snapshot = env.indexer.snapshot()
        assertTrue(env.indexer.apply(last))
        env.indexer.restore(snapshot)
        assertFalse(env.indexer.apply(late))
    }

    @Test
    fun `direct report age and service deadline are enforced`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val digest = ByteArray(32) { 9 }
        val quorum = env.quorum(RosenProtocol.paymentMessage(env.sourcePoolIdBytes(), deal.bytes(4), 0, digest, 1000))
        val fresh = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 1000, quorum, "source", 1030)
        val stale = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 1000, quorum, "stale", 1031)
        assertTrue(env.verifyAction(env.sourceTree(), 2, fresh, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertFalse(env.verifyAction(env.sourceTree(), 2, stale, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertEquals(1180L, fresh.outputs[0].longs(7)[4])
        assertTrue(env.indexer.apply(fresh))

        val staleEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val staleDeal = staleEnv.deal(status = 0)
        staleEnv.indexer.deals[staleDeal.id] = TrackedDeal(staleDeal)
        val staleQuorum = staleEnv.quorum(RosenProtocol.paymentMessage(staleEnv.sourcePoolIdBytes(), staleDeal.bytes(4), 0, digest, 1000))
        val indexedStale = RosenTransactionFactory.sourceReport(staleEnv.indexer, staleDeal, staleEnv.feeInput(), digest, 1000, staleQuorum, "stale", 1031)
        assertFalse(staleEnv.indexer.apply(indexedStale))

        val paid = fresh.outputs[0]
        val earlyPayout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "earlyPayout", 1180)
        val payout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "payout", 1181)
        assertFalse(env.verifyAction(env.payoutTree(), 2, earlyPayout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(env.verifyAction(env.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
    }

    @Test
    fun `voting deadline and dispute burn boundaries are enforced`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val opened = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "opened", 1000)
        assertTrue(env.verifyOpenDispute(opened))
        assertTrue(env.indexer.apply(opened))
        env.installPermits()
        val pending = env.indexer.disputes.values.single().box
        assertEquals(1180L, pending.longs(6)[1])
        val permit = env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(0)
        val digest = ByteArray(32) { 7 }
        val vote = RosenTransactionFactory.vote(env.indexer, pending, permit, digest, "vote", 1180)
        val lateVote = RosenTransactionFactory.vote(env.indexer, pending, permit, digest, "lateVote", 1181)
        assertTrue(env.verifyVote(vote, 0))
        assertFalse(env.verifyVote(lateVote, 0))

        val earlyFinal = RosenTransactionFactory.finalizeDispute(env.indexer, pending, null, "earlyFinal", 1180)
        val finalized = RosenTransactionFactory.finalizeDispute(env.indexer, pending, null, "finalized", 1181)
        assertFalse(env.verifyFinalize(earlyFinal))
        assertTrue(env.verifyFinalize(finalized))

        val earlyBurn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "earlyBurn", 789400)
        val burn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "burn", 789401)
        assertFalse(env.verifyAction(env.disputeTree(), 0, earlyBurn, byteVars = setOf(0)))
        assertTrue(env.verifyAction(env.disputeTree(), 0, burn, byteVars = setOf(0)))
        assertTrue(env.indexer.apply(burn))

        val earlyEnv = RosenFactoryContractSpec().FactoryEnvironment(RosenTiming.FIVE_BLOCK_CANARY)
        val earlyDeal = earlyEnv.deal(status = 0)
        earlyEnv.indexer.deals[earlyDeal.id] = TrackedDeal(earlyDeal)
        val (earlyTree, earlyProof) = earlyEnv.disputeTreeUpdate(earlyDeal)
        val indexedOpen = RosenTransactionFactory.openDispute(earlyEnv.indexer, earlyDeal, earlyEnv.feeInput(), 0, earlyTree, earlyProof, 0, "indexedOpen", 1000)
        assertTrue(earlyEnv.indexer.apply(indexedOpen))
        val earlyPending = earlyEnv.indexer.disputes.values.single().box
        val indexedEarlyBurn = RosenTransactionFactory.burnDispute(earlyEnv.indexer, earlyPending, earlyEnv.feeInput().copy(tokens = emptyList()), "indexedEarlyBurn", 789400)
        assertFalse(earlyEnv.indexer.apply(indexedEarlyBurn))
    }
}
