package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import org.ergoplatform.ErgoAddress
import sigma.ast.ErgoTree
import sigmastate.crypto.SigmaProtocolPrivateInput

class RosenFactoryContractSpec {
    @Test
    fun `factory dispute-backed ServiceMerge binds the pool successor`() {
        val env = FactoryEnvironment()
        val deal = env.withDisputeFlag(env.deal(status = 1), 2)
        val digest = ByteArray(32) { 9 }
        val dispute = env.finalizedDispute(deal, result = 1, kind = 1).let {
            it.copy(registers = it.registers + (9 to BytesValue(digest)))
        }
        val tx = RosenTransactionFactory.serviceMergeDispute(env.indexer, deal, dispute, env.feeInput(), "mergeDispute", 1000)
        assertTrue(env.verifyServiceMerge(tx))
        assertTrue(env.verifyAction(env.vaultTree(), 0, tx, byteVars = setOf(0)))
        assertTrue(env.verifyAction(env.disputeTree(), 4, tx, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.poolTree(), 3, tx, byteVars = setOf(0, 1)))

        val wrongPoolSelector = tx.copy(context = tx.context + (3 to (tx.context.getValue(3) + (1 to byteArrayOf(1)))))
        assertFalse(env.verifyAction(env.poolTree(), 3, wrongPoolSelector, byteVars = setOf(0, 1)))
    }

    @Test
    fun `factory ServiceMerge passes contract and rejects fee mutation`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 1)
        val height = 990L
        val digest = ByteArray(32) { 9 }
        val message = RosenProtocol.paymentMessage(env.destinationId, deal.bytes(4), 1, digest, height)
        val quorum = env.quorum(message)
        val tx = RosenTransactionFactory.serviceMerge(env.indexer, deal, env.feeInput(), digest, height, quorum, "merge", 1000)
        assertEquals(tx.inputs[2].scriptHash, tx.outputs[5].scriptHash)
        assertTrue(env.verifyServiceMerge(tx))
        val mutated = tx.copy(outputs = tx.outputs.mapIndexed { index, output -> if (index == 1) output.copy(value = output.value + 1) else output })
        assertFalse(env.verifyServiceMerge(mutated))
    }

    @Test
    fun `commit takes the height of its block when the deal output has an earlier creation height`() {
        val env = FactoryEnvironment()
        val terms = RosenDealTerms(
            env.vaultIdBytes(), 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        val (tree, proof) = env.commitTreeUpdate(terms)
        val commit = RosenTransactionFactory.commit(
            env.indexer, terms, RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(terms.encode())),
            env.quorum(RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId)), tree, proof, "commit", 1000,
        ).let { tx -> tx.copy(outputs = tx.outputs.map { if (it.scriptHash == "deal") it.copy(creationHeight = 999) else it }) }
        assertTrue(env.verifyCommit(commit))
        assertTrue(env.indexer.apply(commit))
        assertEquals(1000, env.indexer.deals.values.single().box.longs(7)[2])
    }

    @Test
    fun `indexer follows a commit whose outputs come after other outputs`() {
        val env = FactoryEnvironment()
        val terms = RosenDealTerms(
            env.vaultIdBytes(), 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        val (tree, proof) = env.commitTreeUpdate(terms)
        val commit = RosenTransactionFactory.commit(
            env.indexer, terms, RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(terms.encode())),
            env.quorum(RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId)), tree, proof, "commit", 1000,
        ).let { tx -> tx.copy(outputs = listOf(plainBox(), strayBox("deal")) + tx.outputs).withVariables(0, 0 to 2, 7 to 3) }
        assertTrue(env.verifyCommit(commit))
        assertTrue(env.indexer.apply(commit))
        assertEquals("commit:0", env.indexer.vaults.values.single().box.id)
        assertEquals("commit:1", env.indexer.deals.values.single().box.id)
    }

    @Test
    fun `factory OpenDispute passes contract and rejects bad proof`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val tx = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "open", 1000)
        assertEquals(tx.inputs[2].scriptHash, tx.outputs[3].scriptHash)
        assertTrue(env.verifyOpenDispute(tx))
        assertFalse(env.verifyOpenDispute(tx.copy(context = tx.context + (0 to (tx.context.getValue(0) + (3 to ByteArray(32)))))))
    }

    @Test
    fun `factory dispute voting finalization and consumption pass all contract families`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val open = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "open", 1000)
        assertTrue(env.verifyOpenDispute(open))
        assertTrue(env.indexer.apply(open))
        env.installPermits()
        val digest = ByteArray(32) { 9 }
        repeat(5) { index ->
            val dispute = env.indexer.disputes.values.single().box
            val permit = env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(index)
            val vote = RosenTransactionFactory.vote(env.indexer, dispute, permit, digest, "vote$index", 1001 + index)
            assertTrue(env.verifyVote(vote, index))
            assertTrue(env.indexer.apply(vote))
        }
        val duplicate = RosenTransactionFactory.vote(env.indexer, env.indexer.disputes.values.single().box, env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(0), digest, "duplicate", 1006)
        assertFalse(env.verifyVote(duplicate, 0))
        val finalized = RosenTransactionFactory.finalizeDispute(env.indexer, env.indexer.disputes.values.single().box, digest, "finalize", 1010)
        assertTrue(env.verifyFinalize(finalized))
        assertTrue(env.indexer.apply(finalized))
        val report = RosenTransactionFactory.sourceDisputeReport(env.indexer, env.indexer.deals.values.single().box, env.indexer.disputes.values.single().box, env.feeInput(), "consume", 1011)
        assertEquals(report.inputs[2].scriptHash, report.outputs[1].scriptHash)
        assertEquals(report.inputs[3].scriptHash, report.outputs[2].scriptHash)
        assertTrue(env.verifySourceDisputeReport(report))
        assertTrue(env.indexer.apply(report))
        assertTrue(env.indexer.disputes.isEmpty())
    }

    @Test
    fun `factory not-paid dispute and burn paths pass`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val open = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "openNotPaid", 1000)
        assertTrue(env.indexer.apply(open))
        val pending = env.indexer.disputes.values.single().box
        val notPaid = RosenTransactionFactory.finalizeDispute(env.indexer, pending, null, "notPaid", 1181)
        assertTrue(env.verifyFinalize(notPaid))
        val burn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "burn", 789401)
        assertTrue(env.verifyAction(env.disputeTree(), 0, burn, byteVars = setOf(0)))
        assertTrue(env.indexer.apply(burn))
        assertTrue(env.indexer.disputes.isEmpty())
    }

    @Test
    fun `factory dispute-backed no-deal and payout paths pass`() {
        val env = FactoryEnvironment()
        val active = env.deal(status = 0)
        val disputed = env.withDisputeFlag(active, 1)
        val notPaidSource = env.finalizedDispute(disputed, result = 2)
        val noDeal = RosenTransactionFactory.noDealMerge(env.indexer, disputed, env.feeInput(), "noDealDispute", 1161, notPaidSource)
        assertEquals(noDeal.inputs[2].scriptHash, noDeal.outputs[1].scriptHash)
        assertEquals(noDeal.inputs[3].scriptHash, noDeal.outputs[2].scriptHash)
        assertTrue(env.verifyAction(env.noDealTree(), 2, noDeal, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.disputeTree(), 4, noDeal, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.poolTree(), 3, noDeal, byteVars = setOf(0, 1)))

        val paid = env.withDisputeFlag(env.deal(status = 1), 2)
        val notPaidDestination = env.finalizedDispute(paid, result = 2, kind = 1)
        val payout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "payoutDispute", 1101, notPaidDestination)
        assertEquals(payout.inputs[2].scriptHash, payout.outputs[6].scriptHash)
        assertEquals(payout.inputs[3].scriptHash, payout.outputs[7].scriptHash)
        assertTrue(env.verifyAction(env.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(env.verifyAction(env.disputeTree(), 4, payout, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.poolTree(), 3, payout, byteVars = setOf(0, 1)))
    }

    @Test
    fun `factory withdrawal announcement settlement and completion pass contracts and indexer`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val vaultId = env.vaultIdBytes().toHex()
        val announcement = RosenTransactionFactory.announceWithdrawal(env.indexer, vaultId, "announce", 1000)
        assertTrue(env.verifyAction(env.vaultTree(), 0, announcement, byteVars = setOf(0), secrets = listOf(env.ownerSecret())))
        assertTrue(env.indexer.apply(announcement))
        assertEquals(1000L, env.indexer.vaults.getValue(vaultId).box.long(7))

        val refund = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "withdrawRefund", 1161)
        assertTrue(env.verifyAction(env.noDealTree(), 2, refund, byteVars = setOf(0, 1)))
        assertTrue(env.verifyAction(env.vaultTree(), 0, refund, byteVars = setOf(0, 1)))
        assertTrue(env.indexer.apply(refund))
        val settled = env.indexer.vaults.getValue(vaultId).box
        assertEquals(1000L, settled.long(7))
        assertEquals(0L, settled.longs(8)[0])
        assertEquals(100L, settled.token(2).amount)

        assertFailsWith<IllegalArgumentException> {
            RosenTransactionFactory.completeWithdrawal(env.indexer, vaultId, listOf(env.feeInput()), "earlyWithdraw", 6040)
        }
        val recipient = RosenBox("withdraw:0", env.ownerTreeHash(), settled.value, 6041, settled.tokens, emptyMap())
        val completion = RosenTransactionFactory.completeWithdrawal(env.indexer, vaultId, listOf(recipient), "withdraw", 6041)
        assertTrue(env.verifyAction(env.vaultTree(), 0, completion, byteVars = setOf(0), secrets = listOf(env.ownerSecret())))
        val snapshot = env.indexer.snapshot()
        assertTrue(env.indexer.apply(completion))
        assertFalse(vaultId in env.indexer.vaults)
        assertFalse(env.indexer.apply(completion))
        env.indexer.restore(snapshot)
        assertEquals(settled, env.indexer.vaults.getValue(vaultId).box)
    }

    @Test
    fun `factory withdrawal abandons an open deal after the delay`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val vaultId = env.vaultIdBytes().toHex()
        val announcement = RosenTransactionFactory.announceWithdrawal(env.indexer, vaultId, "abandonAnnounce", 1000)
        assertTrue(env.indexer.apply(announcement))
        val vault = env.indexer.vaults.getValue(vaultId).box
        assertTrue(vault.longs(8)[0] > 0L)
        assertTrue(vault.token(2).amount < 100L)

        val recipient = RosenBox("abandon:0", env.ownerTreeHash(), vault.value, 6041, vault.tokens, emptyMap())
        val completion = RosenTransactionFactory.completeWithdrawal(env.indexer, vaultId, listOf(recipient), "abandon", 6041)
        assertTrue(env.verifyAction(env.vaultTree(), 0, completion, byteVars = setOf(0), secrets = listOf(env.ownerSecret())))
        assertTrue(env.indexer.apply(completion))
        assertFalse(vaultId in env.indexer.vaults)
        assertTrue(deal.id in env.indexer.deals)
        assertFailsWith<IllegalStateException> {
            RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "strandedMerge", 6042)
        }
    }

    @Test
    fun `factory user payout passes`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 1)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val tx = RosenTransactionFactory.userPayout(env.indexer, deal, env.feeInput(), "payout", 1101)
        assertEquals(tx.inputs[2].scriptHash, tx.outputs[6].scriptHash)
        assertTrue(env.verifyAction(env.payoutTree(), 2, tx, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(env.indexer.apply(tx))
        assertTrue(env.indexer.deals.isEmpty())
        assertEquals(0L, env.indexer.vaults.values.single().box.longs(8)[0])
    }

    @Test
    fun `factory no-deal merge passes`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val early = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "noDealEarly", 1160)
        assertFalse(env.verifyAction(env.noDealTree(), 2, early, byteVars = setOf(0, 1)))
        val tx = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "noDeal", 1161)
        assertEquals(tx.inputs[2].scriptHash, tx.outputs[1].scriptHash)
        assertTrue(env.verifyAction(env.noDealTree(), 2, tx, byteVars = setOf(0, 1)))
        val relocatedAction = tx.copy(outputs = listOf(tx.outputs[0], tx.outputs[0], tx.outputs[1]))
        assertFalse(env.verifyAction(env.noDealTree(), 2, relocatedAction, byteVars = setOf(0, 1)))
        val snapshot = env.indexer.snapshot()
        assertFalse(env.indexer.apply(relocatedAction))
        env.indexer.restore(snapshot)
        assertTrue(env.indexer.apply(tx))
        assertTrue(env.indexer.deals.isEmpty())
        assertEquals(0L, env.indexer.vaults.values.single().box.longs(8)[0])
    }

    @Test
    fun `factory dispute-backed settlement updates tracked state`() {
        val noDealEnv = FactoryEnvironment()
        val active = noDealEnv.deal(status = 0)
        val disputed = noDealEnv.withDisputeFlag(active, 1)
        noDealEnv.indexer.deals[disputed.id] = TrackedDeal(disputed)
        val notPaidSource = noDealEnv.finalizedDispute(disputed, result = 2)
        val noDeal = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, disputed, noDealEnv.feeInput(), "noDealTracked", 1161, notPaidSource)
        assertTrue(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, noDeal, byteVars = setOf(0, 1)))
        assertTrue(noDealEnv.indexer.apply(noDeal))
        assertTrue(noDealEnv.indexer.deals.isEmpty() && noDealEnv.indexer.disputes.isEmpty())
        assertEquals(100_000_001L, noDealEnv.indexer.pools.getValue(noDealEnv.sourceIdHex).box.token(1).amount)

        val payoutEnv = FactoryEnvironment()
        val paid = payoutEnv.withDisputeFlag(payoutEnv.deal(status = 1), 2)
        payoutEnv.indexer.deals[paid.id] = TrackedDeal(paid)
        val notPaidDestination = payoutEnv.finalizedDispute(paid, result = 2, kind = 1)
        val payout = RosenTransactionFactory.userPayout(payoutEnv.indexer, paid, payoutEnv.feeInput(), "payoutTracked", 1101, notPaidDestination)
        assertTrue(payoutEnv.verifyAction(payoutEnv.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(payoutEnv.indexer.apply(payout))
        assertTrue(payoutEnv.indexer.deals.isEmpty() && payoutEnv.indexer.disputes.isEmpty())
        assertEquals(100_000_001L, payoutEnv.indexer.pools.getValue(payoutEnv.destinationId.toHex()).box.token(1).amount)

    }

    @Test
    fun `indexer follows dispute transactions with variables on the action input and other outputs first`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        env.installPermits()
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val open = RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "open", 1000).let { tx ->
            val (dealOut, trackerOut, dispute, actionOut) = tx.outputs
            tx.copy(outputs = listOf(plainBox(), strayBox("deal"), dealOut, actionOut, strayBox("dispute"), dispute, trackerOut))
                .withVariables(0, 6 to 2, 2 to 5, 12 to 6).withVariablesOnActionInput()
        }
        assertTrue(env.verifyOpenDispute(open))
        assertTrue(env.indexer.apply(open))
        assertEquals("open:0", env.indexer.deals.values.single().box.id)
        assertEquals("open:1", env.indexer.pools.getValue(env.sourceIdHex).box.id)

        val digest = ByteArray(32) { 9 }
        repeat(5) { index ->
            val permit = env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(index)
            val vote = RosenTransactionFactory.vote(env.indexer, env.indexer.disputes.values.single().box, permit, digest, "vote$index", 1001 + index)
                .let { tx -> tx.copy(outputs = listOf(strayBox("permit"), strayBox("dispute")) + tx.outputs).withVariables(0, 0 to 2).withVariables(1, 0 to 3) }
            assertTrue(env.verifyVote(vote, index))
            assertTrue(env.indexer.apply(vote))
            assertEquals("vote$index:0", env.indexer.disputes.values.single().box.id)
            assertEquals("vote$index:1", env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(index).id)
        }
        val finalized = RosenTransactionFactory.finalizeDispute(env.indexer, env.indexer.disputes.values.single().box, digest, "finalize", 1010)
            .let { tx -> tx.copy(outputs = listOf(strayBox("dispute")) + tx.outputs).withVariables(0, 0 to 11) }
        assertTrue(env.verifyFinalize(finalized))
        assertTrue(env.indexer.apply(finalized))

        val report = RosenTransactionFactory.sourceDisputeReport(
            env.indexer, env.indexer.deals.values.single().box, env.indexer.disputes.values.single().box, env.feeInput(), "report", 1011,
        ).let { tx ->
            val (dealOut, actionOut, trackerOut) = tx.outputs
            tx.copy(outputs = listOf(plainBox(), actionOut, strayBox("deal"), dealOut, trackerOut))
                .withVariables(0, 6 to 3).withVariables(3, 1 to 4).withVariables(4, 1 to 4).withVariablesOnActionInput()
        }
        assertTrue(env.verifySourceDisputeReport(report))
        assertTrue(env.indexer.apply(report))
        assertTrue(env.indexer.disputes.isEmpty())
        assertEquals(1L, env.indexer.deals.values.single().box.longs(7)[3])
    }

    @Test
    fun `indexer follows settlements with variables on the action input`() {
        val noDealEnv = FactoryEnvironment()
        val active = noDealEnv.deal(status = 0)
        noDealEnv.indexer.deals[active.id] = TrackedDeal(active)
        val noDeal = RosenTransactionFactory.noDealMerge(noDealEnv.indexer, active, noDealEnv.feeInput(), "noDeal", 1161).let { tx ->
            tx.copy(outputs = listOf(plainBox(), tx.outputs[1], tx.outputs[0])).withVariables(0, 1 to 2).withVariablesOnActionInput()
        }
        assertTrue(noDealEnv.verifyAction(noDealEnv.noDealTree(), 2, noDeal, byteVars = setOf(0, 1)))
        assertTrue(noDealEnv.indexer.apply(noDeal))
        assertTrue(noDealEnv.indexer.deals.isEmpty())
        assertEquals("noDeal:0", noDealEnv.indexer.vaults.values.single().box.id)

        val payoutEnv = FactoryEnvironment()
        val paid = payoutEnv.deal(status = 1)
        payoutEnv.indexer.deals[paid.id] = TrackedDeal(paid)
        val payout = RosenTransactionFactory.userPayout(payoutEnv.indexer, paid, payoutEnv.feeInput(), "payout", 1101).withVariablesOnActionInput()
        assertTrue(payoutEnv.verifyAction(payoutEnv.payoutTree(), 2, payout, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(payoutEnv.indexer.apply(payout))
        assertEquals("payout:0", payoutEnv.indexer.vaults.values.single().box.id)

        val mergeEnv = FactoryEnvironment()
        val reported = mergeEnv.deal(status = 1)
        mergeEnv.indexer.deals[reported.id] = TrackedDeal(reported)
        val digest = ByteArray(32) { 9 }
        val quorum = mergeEnv.quorum(RosenProtocol.paymentMessage(mergeEnv.destinationId, reported.bytes(4), 1, digest, 990))
        val merge = RosenTransactionFactory.serviceMerge(mergeEnv.indexer, reported, mergeEnv.feeInput(), digest, 990, quorum, "merge", 1000)
            .withVariablesOnActionInput()
        assertTrue(mergeEnv.verifyServiceMerge(merge))
        assertTrue(mergeEnv.indexer.apply(merge))
        assertEquals("merge:0", mergeEnv.indexer.vaults.values.single().box.id)
    }

    @Test
    fun `indexer follows a direct source report with variables on the action input and other outputs first`() {
        val env = FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val digest = ByteArray(32) { 9 }
        val quorum = env.quorum(RosenProtocol.paymentMessage(env.sourcePoolIdBytes(), deal.bytes(4), 0, digest, 990))
        val report = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 990, quorum, "report", 1000).let { tx ->
            tx.copy(outputs = listOf(plainBox(), tx.outputs[1], strayBox("deal"), tx.outputs[0])).withVariables(0, 6 to 3).withVariablesOnActionInput()
        }
        assertTrue(env.verifyAction(env.sourceTree(), 2, report, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
        assertTrue(env.indexer.apply(report))
        assertEquals("report:0", env.indexer.deals.values.single().box.id)
    }

    private fun plainBox() = RosenBox("plain", "other", 1_000_000, 100, emptyList(), emptyMap())

    /** Anyone can send a box without tokens or registers to a contract address. */
    private fun strayBox(scriptHash: String) = RosenBox("stray", scriptHash, 1_000_000, 100, emptyList(), emptyMap())

    private fun ChainTransaction.withVariables(input: Int, vararg values: Pair<Int, Int>) =
        copy(context = context + (input to context.getValue(input) + values.map { (variable, value) -> variable to byteArrayOf(value.toByte()) }))

    /** Input 0 keeps its action selector and gets a misleading variable 1. The contracts read the others on the action input. */
    private fun ChainTransaction.withVariablesOnActionInput() = copy(
        context = context + mapOf(0 to mapOf(0 to context.getValue(0).getValue(0), 1 to byteArrayOf(99)), 2 to variables(2)),
        signatureLists = if (signatureLists.isEmpty()) emptyMap() else mapOf(2 to signatures(2)),
    )

    @Test
    fun `factory DissolvePool passes all contracts and indexer removes pool`() {
        val env = FactoryEnvironment()
        env.installPermits()
        val tracker = env.formedPoolWithRealId()
        val quorum = env.quorum(RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), tracker.id.hexToBytes()))
        val tx = RosenTransactionFactory.dissolvePool(
            env.indexer, env.sourceIdHex, env.feeInput(), quorum, "dissolve", 1001,
        )
        assertTrue(env.verifyDissolve(tx))
        assertEquals(10, tx.outputs.size)
        val snapshot = env.indexer.snapshot()
        val onActionInput = tx.withVariablesOnActionInput()
        assertTrue(env.verifyDissolve(onActionInput))
        assertTrue(env.indexer.apply(onActionInput))
        env.indexer.restore(snapshot)
        assertTrue(env.indexer.apply(tx))
        assertFalse(env.indexer.pools.containsKey(env.sourceIdHex))
        assertTrue(env.sourceIdHex in env.indexer.dissolvedPools)
        assertFalse(env.indexer.apply(tx))
        assertTrue(env.sourceIdHex in env.indexer.dissolvedPools)
        val restored = RosenIndexer(env.indexer.manifest).also { it.restore(env.indexer.snapshot()) }
        assertTrue(env.sourceIdHex in restored.dissolvedPools)
        assertEquals(tx.outputs[9].id, restored.actions.values.single { it.token(0).id == restored.manifest.dissolveActionNft }.id)
        assertEquals(tx.outputs[9].id, env.indexer.actions.values.single { it.token(0).id == env.indexer.manifest.dissolveActionNft }.id)
        assertTrue(tx.outputs.none { output ->
            output.tokens.any { it.id == env.sourceIdHex || it.id == "cd".repeat(32) || it.id == "ab".repeat(32) }
        })
    }

    @Test
    fun `a second pool dissolves with the action recreated by the first dissolution`() {
        val env = FactoryEnvironment()
        env.installPermits()
        env.installPermits(env.destinationId)
        val sourceTracker = env.formedPoolWithRealId()
        val destinationTracker = env.formedPoolWithRealId(env.destinationId)
        val destinationIdHex = env.destinationId.toHex()
        val first = RosenTransactionFactory.dissolvePool(
            env.indexer, env.sourceIdHex, env.feeInput(),
            env.quorum(RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), sourceTracker.id.hexToBytes())), "dissolveFirst", 1001,
        ).let { env.withRealBoxIds(it) }
        assertTrue(env.verifyDissolve(first))
        assertTrue(env.indexer.apply(first))
        assertTrue(env.indexer.pools.containsKey(destinationIdHex))

        val second = RosenTransactionFactory.dissolvePool(
            env.indexer, destinationIdHex, env.feeInput().copy(id = "fee2"),
            env.quorum(RosenProtocol.dissolveMessage(env.destinationId, destinationTracker.id.hexToBytes())), "dissolveSecond", 1002,
        )
        assertEquals(first.outputs[9].id, second.inputs[2].id)
        assertTrue(env.verifyDissolve(second))
        assertTrue(env.indexer.apply(second))
        assertEquals(setOf(env.sourceIdHex, destinationIdHex), env.indexer.dissolvedPools)
        assertEquals(second.outputs[9].id, env.indexer.actions.values.single { it.token(0).id == env.indexer.manifest.dissolveActionNft }.id)
    }

    @Test
    fun `DissolvePool that burns or moves the action NFT is rejected by the contract and the indexer`() {
        val env = FactoryEnvironment()
        env.installPermits()
        val tracker = env.formedPoolWithRealId()
        val quorum = env.quorum(RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), tracker.id.hexToBytes()))
        val tx = RosenTransactionFactory.dissolvePool(
            env.indexer, env.sourceIdHex, env.feeInput(), quorum, "dissolveCustody", 1001,
        )
        assertTrue(env.verifyDissolve(tx))
        val snapshot = env.indexer.snapshot()
        val action = tx.outputs[9]
        val change = RosenBox("dissolveCustody:change", env.operatorP2pkHash(0), 1_000_000, 1001, emptyList(), emptyMap())
        listOf(
            "burned" to tx.outputs.dropLast(1),
            "burned with change at 9" to tx.outputs.dropLast(1) + change,
            "moved to a key" to tx.outputs.dropLast(1) + action.copy(scriptHash = env.operatorP2pkHash(0)),
            "after output 9" to tx.outputs.dropLast(1) + change + action,
            "less ERG" to tx.outputs.dropLast(1) + action.copy(value = action.value - 1),
            "extra token" to tx.outputs.dropLast(1) + action.copy(tokens = action.tokens + RosenToken("ee".repeat(32), 1L)),
        ).forEach { (name, outputs) ->
            val mutated = tx.copy(outputs = outputs)
            assertFalse(env.verifyDissolve(mutated), name)
            env.indexer.restore(snapshot)
            assertFalse(env.indexer.apply(mutated), name)
        }
        env.indexer.restore(snapshot)
        assertTrue(env.indexer.apply(tx.copy(outputs = tx.outputs + change)))
    }

    @Test
    fun `factory DissolvePool rejects missing permits wrong refunds bad quorum redirected tokens and extra inputs`() {
        val env = FactoryEnvironment()
        env.installPermits()
        val tracker = env.formedPoolWithRealId()
        val quorum = env.quorum(RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), tracker.id.hexToBytes()))
        val tx = RosenTransactionFactory.dissolvePool(
            env.indexer, env.sourceIdHex, env.feeInput(), quorum, "dissolveReject", 1001,
        )
        assertTrue(env.verifyDissolve(tx))
        val snapshot = env.indexer.snapshot()
        fun assertRejected(mutated: ChainTransaction) {
            assertFalse(env.verifyDissolve(mutated))
            env.indexer.restore(snapshot)
            assertFalse(env.indexer.apply(mutated))
        }

        val operatorTokenId = tracker.byteLists(9)[0].toHex()
        val poolNftId = tracker.token(0).id
        val permit0 = tx.inputs[3]

        assertRejected(tx.copy(inputs = tx.inputs.dropLast(1)))
        assertRejected(tx.copy(inputs = tx.inputs + env.feeInput()))
        assertRejected(tx.copy(inputs = tx.inputs.toMutableList().also { it[1] = permit0 }))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 0) output.copy(scriptHash = env.operatorP2pkHash(1)) else output
        }))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 0) output.copy(value = output.value + 1) else output
        }))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 0) output.copy(tokens = output.tokens + RosenToken(operatorTokenId, 1L)) else output
        }))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 0) output.copy(tokens = output.tokens + RosenToken(poolNftId, 1L)) else output
        }))
        assertRejected(tx.copy(signatureLists = mapOf(0 to mapOf(2 to tx.signatureLists.getValue(0).getValue(2).dropLast(1)))))
        assertRejected(tx.copy(context = tx.context + (0 to (tx.context.getValue(0) + (1 to byteArrayOf(4, 3, 2, 1, 0))))))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 8) output.copy(scriptHash = env.operatorP2pkHash(0)) else output
        }))
        assertRejected(tx.copy(outputs = tx.outputs.mapIndexed { index, output ->
            if (index == 8) output.copy(value = output.value - 1) else output
        }))
        assertRejected(tx.copy(outputs = tx.outputs.take(8)))
    }

    internal inner class FactoryEnvironment(private val timing: RosenTiming = RosenTiming.DEFAULT) {
        val driver = RosenOffchainFixture(activatedVersion = 3)
        private val tree = driver.p2pkTree
        private val treeHash = SigmaBridge.blake2b256(tree.bytes())
        private val owner = BigInteger.valueOf(100)
        private val operators = List(8) { BigInteger.valueOf(it + 1L) }
        private val vaultId = ByteArray(32) { 1 }
        private val collateralId = ByteArray(32) { 5 }
        private val dealTokenId = ByteArray(32) { 6 }
        private val sourceId = ByteArray(32) { 2 }
        val sourceIdHex = sourceId.toHex()
        val destinationId = ByteArray(32) { 3 }
        private val attestationId = ByteArray(32) { 4 }
        private val avlHelper = SigmaBridge.avlEmptyInsertOnly(40, 32)
        private val avl = avlHelper.tree()
        private val vaultAvlHelper = SigmaBridge.avlEmptyInsertOnly()
        private val vaultAvl = vaultAvlHelper.tree()
        private val actionNft = ByteArray(32) { 23 }
        private val openNft = ByteArray(32) { 21 }
        private val reportNft = ByteArray(32) { 20 }
        private val noDealNft = ByteArray(32) { 22 }
        private val payoutNft = ByteArray(32) { 24 }
        private val admitNft = ByteArray(32) { 25 }
        private val dissolveNft = ByteArray(32) { 26 }
        private val serviceTree by lazy { ContractCompiler.compileResourceV6("rosen_deal_service_merge.es", actionConstants()) }
        private val noDealTree by lazy { ContractCompiler.compileResourceV6("rosen_deal_no_deal_merge.es", actionConstants()) }
        private val payoutTree by lazy { ContractCompiler.compileResourceV6("rosen_deal_user_payout.es", actionConstants()) }
        private val admitTree by lazy { ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf("TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())), "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())), "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L), "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(admitNft))) }
        private val openTree by lazy { ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", actionConstants()) }
        private val sourceTree by lazy { ContractCompiler.compileResourceV6("rosen_deal_source_report.es", actionConstants()) }
        private val vaultTree by lazy {
            ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
                "DEAL_SCRIPT_HASH" to ConstValue.Bytes(treeHash),
                "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(disputeScriptHash),
                "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())),
                "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000L),
                "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "UI_FEE_BPS" to ConstValue.LongNum(5L),
                "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
                "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
                "UI_RECIPIENT_HASH" to ConstValue.Bytes(treeHash),
            ) + timing.compilerConstants())
        }
        private val disputeTree by lazy { ContractCompiler.compileResourceV6("rosen_dispute.es", actionNftConstants()) }
        private val permitTree by lazy {
            ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
                "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(disputeTree.bytes())),
                "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
            ))
        }
        private val disputeScriptHash by lazy { SigmaBridge.blake2b256(disputeTree.bytes()) }
        private val poolTree by lazy { ContractCompiler.compileResourceV6("rosen_pool.es", poolTreeConstants()) }
        private val dissolveTree by lazy {
            ContractCompiler.compileResourceV6("rosen_pool_dissolve.es", mapOf(
                "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
                "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())),
                "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permitTree.bytes())),
            ) + timing.compilerConstants())
        }
        private val operatorP2pkTrees by lazy {
            operators.indices.associate { operatorP2pkHash(it) to operatorP2pkTree(it) }
        }
        private val ownerTree = SigmaBridge.p2pkTree(dlog(operators[0]).publicImage())
        private val ownerTreeHash = SigmaBridge.blake2b256(ownerTree.bytes())
        private val backupHash = treeHash
        private val avlModels = mutableMapOf(treeKey(avl).toHex() to avl, treeKey(vaultAvl).toHex() to vaultAvl)
        private val adapter by lazy {
            RosenAppkitAdapter(
            mapOf("pool" to poolTree, "deal" to tree, "vault" to vaultTree, "dispute" to disputeTree, "permit" to permitTree, "report" to sourceTree, "merge" to serviceTree, "noDeal" to noDealTree, "payout" to payoutTree, "admit" to admitTree, "open" to openTree, "dissolve" to dissolveTree, "other" to tree, treeHash.toHex() to tree, ownerTreeHash.toHex() to ownerTree, backupHash.toHex() to tree) + operatorP2pkTrees,
            avlModels,
            mapOf(RosenSchnorr.publicKey(owner).toHex() to SigmaBridge.groupElement(SigmaBridge.ecp(dlog(owner)))),
        ) }
        val indexer = RosenIndexer(manifest())

        init {
            listOf(sourceId, destinationId, attestationId).forEach { indexer.pools[it.toHex()] = TrackedPool(pool(it)) }
            indexer.vaults[vaultId.toHex()] = TrackedVault(vault())
            indexer.registerActionGenesis(RosenBox("merge0", "merge", 1_000_000, 100, listOf(RosenToken(actionNft.toHex(), 1)), emptyMap()), actionNft.toHex())
            indexer.registerActionGenesis(RosenBox("open0", "open", 1_000_000, 100, listOf(RosenToken(openNft.toHex(), 1)), emptyMap()), openNft.toHex())
            indexer.registerActionGenesis(RosenBox("report0", "report", 1_000_000, 100, listOf(RosenToken(reportNft.toHex(), 1)), emptyMap()), reportNft.toHex())
            indexer.registerActionGenesis(RosenBox("noDeal0", "noDeal", 1_000_000, 100, listOf(RosenToken(noDealNft.toHex(), 1)), emptyMap()), noDealNft.toHex())
            indexer.registerActionGenesis(RosenBox("payout0", "payout", 1_000_000, 100, listOf(RosenToken(payoutNft.toHex(), 1)), emptyMap()), payoutNft.toHex())
            indexer.registerActionGenesis(RosenBox("dissolve0", "dissolve", 1_000_000, 100, listOf(RosenToken(dissolveNft.toHex(), 1)), emptyMap()), dissolveNft.toHex())
        }

        fun deal(status: Long): RosenBox {
            val box = RosenBox(
                "deal0", "deal", 8_000_000, 800, listOf(RosenToken(dealTokenId.toHex(), 1), RosenToken(collateralId.toHex(), 100_000)),
                mapOf(
                    4 to BytesValue(ByteArray(32) { 42 }), 5 to BytesValue(backupHash),
                    6 to BytesListValue(listOf(vaultId, sourceId, destinationId, attestationId, treeHash)),
                    7 to LongsValue(listOf(0, 100_000, 800, status, 1100, 2_000_000, 0)), 8 to BytesValue(ByteArray(0)),
                ),
            )
            return box.copy(id = adapter.box(box).id().toHex())
        }

        fun feeInput() = RosenBox("fee", "other", 1_000_000, 100, emptyList(), emptyMap())

        fun operatorP2pkTree(index: Int): ErgoTree = SigmaBridge.p2pkTree(dlog(operators[index]).publicImage())
        fun operatorP2pkHash(index: Int): String = SigmaBridge.blake2b256(operatorP2pkTree(index).bytes()).toHex()

        fun formedPoolWithRealId(poolId: ByteArray = sourceId): RosenBox {
            val tracked = indexer.pools.getValue(poolId.toHex())
            val base = tracked.box.copy(tokens = tracked.box.tokens.take(2))
            val real = base.copy(id = adapter.box(base).id().toHex())
            tracked.box = real
            return real
        }

        fun withRealBoxIds(transaction: ChainTransaction): ChainTransaction = transaction.copy(
            outputs = transaction.outputs.mapIndexed { index, output ->
                val chained = output.copy(transactionId = transaction.id, outputIndex = index)
                chained.copy(id = adapter.box(chained).id().toHex())
            },
        )

        fun quorum(message: ByteArray) = p2pgate.rosen.offchain.nostr.QuorumStamp(
            ByteArray(5) { it.toByte() }, operators.take(5).map { RosenSchnorr.sign(it, message) },
        )

        fun disputeTreeUpdate(deal: RosenBox): Pair<ByteArray, ByteArray> {
            val key = vaultId + ByteBuffer8(deal.longs(7)[0])
            val origin = deal.id.ergoTransactionId().hexToBytes()
            avlHelper.insert(key, origin)
            val proof = avlHelper.proof()
            val updated = avl.updateDigest(SigmaBridge.collFrom(avlHelper.digest()))
            avlModels[treeKey(updated).toHex()] = updated
            return treeKey(updated) to proof
        }

        fun commitTreeUpdate(terms: RosenDealTerms): Pair<ByteArray, ByteArray> {
            vaultAvlHelper.insert(ByteBuffer8(terms.nonce + 1), terms.dealId)
            val proof = vaultAvlHelper.proof()
            val updated = vaultAvl.updateDigest(SigmaBridge.collFrom(vaultAvlHelper.digest()))
            avlModels[treeKey(updated).toHex()] = updated
            return treeKey(updated) to proof
        }

        fun installPermits(poolId: ByteArray = sourceId) {
            operators.forEachIndexed { index, secret ->
                val permit = RosenBox(
                    "permit${poolId[0]}-$index", "permit", 501_000_000, 100,
                    listOf(RosenToken("cd".repeat(32), 1), RosenToken("ee".repeat(32), 50_000)),
                    mapOf(4 to BytesValue(RosenSchnorr.publicKey(secret)), 5 to BytesValue(poolId), 6 to LongValue(index.toLong()), 7 to LongValue(100)),
                )
                indexer.pools.getValue(poolId.toHex()).permits[index] = permit
            }
        }

        fun verifyVote(tx: ChainTransaction, operatorIndex: Int): Boolean {
            val inputs = adapter.boxes(tx.inputs)
            val data = adapter.boxes(tx.dataInputs)
            val outputs = adapter.candidates(tx.outputs)
            val disputeOk = driver.verifySpend(
                disputeTree, adapter.box(tx.inputs[0]), inputs, data, outputs, tx.height,
                vars = adapter.vars(tx, 0, emptySet(), setOf(0, 1)),
            )
            val permitOk = driver.verifySpend(
                permitTree, adapter.box(tx.inputs[1]), inputs, data, outputs, tx.height,
                vars = adapter.vars(tx, 1, emptySet(), setOf(0)), secrets = listOf(dlog(operators[operatorIndex])),
            )
            return disputeOk && permitOk
        }

        fun verifyCommit(tx: ChainTransaction): Boolean = driver.verifySpend(
            vaultTree, adapter.box(tx.inputs[0]), adapter.boxes(tx.inputs), adapter.boxes(tx.dataInputs), adapter.candidates(tx.outputs), tx.height,
            vars = adapter.vars(tx, 0, emptySet(), setOf(0, 7)),
        )

        fun verifyFinalize(tx: ChainTransaction): Boolean = driver.verifySpend(
            disputeTree, adapter.box(tx.inputs[0]), adapter.boxes(tx.inputs), adapter.boxes(tx.dataInputs), adapter.candidates(tx.outputs), tx.height,
            vars = adapter.vars(tx, 0, emptySet(), setOf(0)),
        )

        fun verifySourceDisputeReport(tx: ChainTransaction): Boolean {
            val inputs = adapter.boxes(tx.inputs)
            val outputs = adapter.candidates(tx.outputs)
            val sourceOk = driver.verifySpend(
                sourceTree, adapter.box(tx.inputs[2]), inputs, emptyList(), outputs, tx.height,
                vars = adapter.vars(tx, 2, setOf(3), setOf(0, 1, 6)),
            )
            val disputeOk = driver.verifySpend(
                disputeTree, adapter.box(tx.inputs[4]), inputs, emptyList(), outputs, tx.height,
                vars = adapter.vars(tx, 4, emptySet(), setOf(0, 1)),
            )
            val poolOk = driver.verifySpend(
                poolTree, adapter.box(tx.inputs[3]), inputs, emptyList(), outputs, tx.height,
                vars = adapter.vars(tx, 3, emptySet(), setOf(0, 1)),
            )
            return sourceOk && disputeOk && poolOk
        }

        fun verifyDissolve(tx: ChainTransaction): Boolean {
            if (tx.inputs.size != 11 || tx.outputs.size < 9) return false
            val inputs = adapter.boxes(tx.inputs)
            val outputs = adapter.candidates(tx.outputs)
            val actionOk = driver.verifySpend(
                dissolveTree, adapter.box(tx.inputs[2]), inputs, emptyList(), outputs, tx.height,
                vars = adapter.vars(tx, 2, emptySet(), emptySet()),
            )
            val poolOk = driver.verifySpend(
                poolTree, adapter.box(tx.inputs[0]), inputs, emptyList(), outputs, tx.height,
                vars = adapter.vars(tx, 0, emptySet(), setOf(0)),
            )
            val permitsOk = (3..10).all { index ->
                driver.verifySpend(
                    permitTree, adapter.box(tx.inputs[index]), inputs, emptyList(), outputs, tx.height,
                    vars = adapter.vars(tx, index, emptySet(), emptySet()),
                )
            }
            return actionOk && poolOk && permitsOk
        }

        fun verifyServiceMerge(tx: ChainTransaction): Boolean = driver.verifySpend(
            serviceTree, adapter.box(tx.inputs[2]), adapter.boxes(tx.inputs), adapter.boxes(tx.dataInputs), adapter.candidates(tx.outputs), tx.height,
            vars = adapter.vars(tx, 2, longVars = setOf(3), byteVars = setOf(0, 1, 6, 7, 8, 9, 10)),
        )

        fun verifyOpenDispute(tx: ChainTransaction): Boolean = driver.verifySpend(
            openTree, adapter.box(tx.inputs[2]), adapter.boxes(tx.inputs), adapter.boxes(tx.dataInputs), adapter.candidates(tx.outputs), tx.height,
            vars = adapter.vars(tx, 2, longVars = emptySet(), byteVars = setOf(0, 1, 2, 4, 6, 12)),
        )

        fun sourceTree(): ErgoTree = sourceTree
        fun noDealTree(): ErgoTree = noDealTree
        fun payoutTree(): ErgoTree = payoutTree
        fun vaultTree(): ErgoTree = vaultTree
        fun disputeTree(): ErgoTree = disputeTree
        fun poolTree(): ErgoTree = poolTree
        fun permitTree(): ErgoTree = permitTree
        fun admitTree(): ErgoTree = admitTree
        fun dissolveTree(): ErgoTree = dissolveTree
        fun ownerTreeHash(): String = ownerTreeHash.toHex()
        fun ownerAddress(network: org.ergoplatform.appkit.NetworkType): ErgoAddress =
            org.ergoplatform.appkit.Address.fromSigmaBoolean(dlog(owner).publicImage(), network).ergoAddress
        fun appkitAdapter(): RosenAppkitAdapter = adapter
        fun operatorSecret(index: Int): SigmaProtocolPrivateInput<*> = dlog(operators[index])
        fun ownerSecret(): SigmaProtocolPrivateInput<*> = dlog(owner)
        fun operatorBigInteger(index: Int): BigInteger = operators[index]
        fun ownerBigInteger(): BigInteger = owner
        fun vaultIdBytes(): ByteArray = vaultId
        fun sourcePoolIdBytes(): ByteArray = sourceId
        fun destinationPoolIdBytes(): ByteArray = destinationId
        fun attestationPoolIdBytes(): ByteArray = attestationId
        fun collateralTokenIdBytes(): ByteArray = collateralId
        fun dealTokenIdBytes(): ByteArray = dealTokenId
        fun backupRecipientHash(): ByteArray = backupHash
        fun withDealId(box: RosenBox, dealId: ByteArray): RosenBox = box.copy(registers = box.registers + (4 to BytesValue(dealId)))

        fun verifyAction(
            tree: ErgoTree,
            selfIndex: Int,
            tx: ChainTransaction,
            longVars: Set<Int> = emptySet(),
            byteVars: Set<Int>,
            secrets: List<SigmaProtocolPrivateInput<*>> = emptyList(),
        ): Boolean = driver.verifySpend(
            tree, adapter.box(tx.inputs[selfIndex]), adapter.boxes(tx.inputs), adapter.boxes(tx.dataInputs), adapter.candidates(tx.outputs), tx.height,
            vars = adapter.vars(tx, selfIndex, longVars, byteVars), secrets = secrets,
        )

        fun withDisputeFlag(deal: RosenBox, flag: Long): RosenBox {
            val numbers = deal.longs(7).toMutableList().also { it[6] = flag }
            return deal.copy(registers = deal.registers + (7 to LongsValue(numbers)) + (8 to BytesValue(deal.originId())))
        }

        fun finalizedDispute(deal: RosenBox, result: Long, kind: Long = 0): RosenBox {
            val origin = deal.originId()
            val dispute = RosenBox(
                "notPaid${kind}", "dispute", 1_000_000, 1000, listOf(RosenToken("ab".repeat(32), 1)),
                mapOf(
                    4 to BytesValue(origin), 5 to BytesValue(deal.byteLists(6)[0] + ByteBuffer8(deal.longs(7)[0])),
                    6 to LongsValue(listOf(1000, 1100, kind, result, 990)),
                    7 to BytesListValue(listOf(deal.byteLists(6)[if (kind == 0L) 1 else 2], deal.bytes(4))),
                    8 to BytesListValue(List(8) { ByteArray(0) }), 9 to BytesValue(ByteArray(0)),
                ),
            )
            indexer.disputes[dispute.id] = TrackedDispute(dispute)
            return dispute
        }

        fun preFormationPool(formedCount: Int = 1): TrackedPool {
            val source = indexer.pools.getValue(sourceIdHex)
            val tokens = source.box.tokens.take(2) +
                if (formedCount < 8) listOf(source.box.tokens[2].copy(amount = (8 - formedCount).toLong())) else emptyList()
            val pool = source.box.copy(
                tokens = tokens,
                registers = source.box.registers + (4 to BytesListValue(source.box.byteLists(4).mapIndexed { index, key -> if (index < formedCount) key else ByteArray(0) })) +
                    (6 to LongsValue(source.box.longs(6).toMutableList().also { it[0] = formedCount.toLong() })),
            )
            return TrackedPool(pool, source.permits.filterKeys { it < formedCount }.toMutableMap())
        }

        private fun pool(id: ByteArray): RosenBox = RosenBox(
            "pool${id[0]}", "pool", 2_000_000, 100,
            listOf(RosenToken(id.toHex(), 1), RosenToken("ab".repeat(32), 100_000_000), RosenToken("cd".repeat(32), 0)),
            mapOf(
                4 to BytesListValue(operators.map(RosenSchnorr::publicKey)), 5 to TreeValue(treeKey(avl)),
                6 to LongsValue(listOf(8, 5, timing.votingPeriod, 50_000, 500_000_000)), 7 to BytesValue(treeHash), 8 to BytesValue("ee".repeat(32).hexToBytes()),
                9 to BytesListValue(listOf("cd".repeat(32).hexToBytes(), "ab".repeat(32).hexToBytes())),
            ),
        )

        private fun vault(): RosenBox = RosenBox(
            "vault0", "vault", 20_000_000, 800,
            listOf(RosenToken(vaultId.toHex(), 1), RosenToken(collateralId.toHex(), 1_000_000), RosenToken(dealTokenId.toHex(), 99)),
            mapOf(
                4 to GroupValue(RosenSchnorr.publicKey(owner)), 5 to TreeValue(treeKey(vaultAvl)), 6 to LongValue(0), 7 to LongValue(0),
                8 to LongsValue(listOf(100_000, 0)), 9 to BytesValue(attestationId),
            ),
        )

        private fun manifest() = DeploymentManifest(
            deploymentId = ByteArray(32) { 4 }, poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal",
            disputeScriptHash = "dispute", permitScriptHash = "permit", actionScripts = mapOf(actionNft.toHex() to "merge", openNft.toHex() to "open", reportNft.toHex() to "report", noDealNft.toHex() to "noDeal", payoutNft.toHex() to "payout", admitNft.toHex() to "admit", dissolveNft.toHex() to "dissolve"),
            admitOperatorActionNft = admitNft.toHex(), sourceReportActionNft = reportNft.toHex(), openDisputeActionNft = openNft.toHex(),
            serviceMergeActionNft = actionNft.toHex(), noDealMergeActionNft = noDealNft.toHex(), userPayoutActionNft = payoutNft.toHex(), dissolveActionNft = dissolveNft.toHex(), operatorRsnStake = 50_000, operatorErgStake = 500_000_000,
            rsnTokenId = "ee".repeat(32), emptyTree = treeKey(avl), dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000,
            settlementReserve = 5_000_000, vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000,
            permitMinNanoErg = 1_000_000, uiRecipientHash = treeHash, timing = timing,
        )

        private fun poolTreeConstants() = mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(treeHash),
            "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(treeHash),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(disputeScriptHash),
            "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 20 }),
            "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 21 }),
            "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 22 }),
            "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 23 }),
            "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 24 }),
            "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 25 }),
            "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(dissolveNft),
        ) + timing.compilerConstants()

        private fun actionNftConstants() = mapOf(
            "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 20 }),
            "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 21 }),
            "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 22 }),
            "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 23 }),
            "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(ByteArray(32) { 24 }),
        ) + timing.compilerConstants()

        private fun actionConstants() = actionNftConstants() + mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(treeHash),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(disputeScriptHash),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(poolTree.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L), "UI_FEE_BPS" to ConstValue.LongNum(5L),
        )

        private fun dlog(secret: BigInteger) = sigmastate.crypto.DLogProtocol.DLogProverInput(secret)
    }
}

private fun ByteBuffer8(value: Long): ByteArray = java.nio.ByteBuffer.allocate(8).putLong(value).array()

private fun treeKey(tree: sigma.AvlTree): ByteArray = SigmaBridge.avlDigest(tree)
