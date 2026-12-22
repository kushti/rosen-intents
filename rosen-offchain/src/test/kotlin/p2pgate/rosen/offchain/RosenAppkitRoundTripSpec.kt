package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.ergoplatform.ErgoLikeTransaction
import org.ergoplatform.ErgoLikeTransactionSerializer
import org.ergoplatform.appkit.NetworkType

class RosenAppkitRoundTripSpec {
    @Test
    fun `direct settlement and dispute transactions survive AppKit JSON and sigma bytes`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        val terms = RosenDealTerms(
            env.vaultIdBytes(), 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, env.backupRecipientHash(),
            100_000, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100,
            env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        val preDealQuorum = env.quorum(RosenProtocol.preDealMessage(env.attestationPoolIdBytes(), terms.dealId))
        val (tree, proof) = env.commitTreeUpdate(terms)
        val commit = env.withRealBoxIds(RosenTransactionFactory.commit(
            env.indexer, terms, RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(terms.encode())),
            preDealQuorum, tree, proof, "commit", 1000,
        ))
        assertRoundTrip(env, commit, mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7))))

        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val digest = ByteArray(32) { 9 }
        val sourceQuorum = env.quorum(RosenProtocol.paymentMessage(env.sourcePoolIdBytes(), deal.bytes(4), 0, digest, 990))
        val source = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), digest, 990, sourceQuorum, "source", 1000)
        assertEquals(source.inputs[2].scriptHash, source.outputs[1].scriptHash)
        assertRoundTrip(env, source, mapOf(
            0 to RosenContextTypes(setOf(3), setOf(0, 1, 6)), 2 to RosenContextTypes(setOf(3), setOf(0, 1, 6)),
        ))

        val paid = env.deal(status = 1)
        val destinationQuorum = env.quorum(RosenProtocol.paymentMessage(env.destinationId, paid.bytes(4), 1, digest, 990))
        val merge = RosenTransactionFactory.serviceMerge(env.indexer, paid, env.feeInput(), digest, 990, destinationQuorum, "merge", 1000)
        assertRoundTrip(env, merge, mapOf(
            0 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
            1 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
            2 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
        ))

        val noDeal = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "noDeal", 1161)
        assertRoundTrip(env, noDeal, mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1)),
        ))
        val payout = RosenTransactionFactory.userPayout(env.indexer, paid, env.feeInput(), "payout", 1101)
        assertRoundTrip(env, payout, mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
        ))

        val pending = env.finalizedDispute(env.withDisputeFlag(deal, 1), result = 2)
        val burn = RosenTransactionFactory.burnDispute(env.indexer, pending, env.feeInput().copy(tokens = emptyList()), "burn", 789401)
        assertRoundTrip(env, burn, mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
    }

    @Test
    fun `withdrawal context and token burning survive AppKit round trips`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        val vaultId = env.vaultIdBytes().toHex()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val announcement = RosenTransactionFactory.announceWithdrawal(env.indexer, vaultId, "appkitAnnounce", 1000)
        assertRoundTrip(env, announcement, mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
        assertTrue(env.indexer.apply(announcement))

        val refund = RosenTransactionFactory.noDealMerge(env.indexer, deal, env.feeInput(), "appkitWithdrawRefund", 1161)
        assertTrue(env.indexer.apply(refund))
        val vault = env.indexer.vaults.getValue(vaultId).box
        val burnAll = RosenBox("appkitWithdraw:0", env.ownerTreeHash(), vault.value, 6041, emptyList(), emptyMap())
        val completion = RosenTransactionFactory.completeWithdrawal(env.indexer, vaultId, listOf(burnAll), "appkitWithdraw", 6041)
        assertRoundTrip(env, completion, mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
        assertTrue(completion.outputs[0].tokens.isEmpty())
        assertEquals(3, completion.inputs[0].tokens.size)
    }

    @Test
    fun `dispute votes finalization and consume forms preserve every context extension`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        val deal = env.deal(status = 0)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val (tree, proof) = env.disputeTreeUpdate(deal)
        val open = env.withRealBoxIds(RosenTransactionFactory.openDispute(env.indexer, deal, env.feeInput(), 0, tree, proof, 0, "open", 1000))
        assertRoundTrip(env, open, mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
            3 to RosenContextTypes(byteVariables = setOf(0)),
        ))
        assertTrue(env.indexer.apply(open))
        env.installPermits()
        val digest = ByteArray(32) { 8 }
        repeat(5) { index ->
            val dispute = env.indexer.disputes.values.single().box
            val vote = env.withRealBoxIds(RosenTransactionFactory.vote(env.indexer, dispute, env.indexer.pools.getValue(env.sourceIdHex).permits.getValue(index), digest, "vote$index", 1001 + index))
            assertRoundTrip(env, vote, mapOf(
                0 to RosenContextTypes(byteVariables = setOf(0, 1)), 1 to RosenContextTypes(byteVariables = setOf(0)),
            ))
            assertTrue(env.indexer.apply(vote))
        }
        val voted = env.indexer.disputes.values.single().box
        val finalized = env.withRealBoxIds(RosenTransactionFactory.finalizeDispute(env.indexer, voted, digest, "finalizePaid", 1010))
        assertRoundTrip(env, finalized, mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
        assertTrue(env.indexer.apply(finalized))
        val report = RosenTransactionFactory.sourceDisputeReport(
            env.indexer, env.indexer.deals.values.single().box, env.indexer.disputes.values.single().box,
            env.feeInput(), "consume", 1011,
        )
        assertRoundTrip(env, report, mapOf(
            0 to RosenContextTypes(setOf(3), setOf(0, 1, 6)), 2 to RosenContextTypes(setOf(3), setOf(0, 1, 6)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)), 4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        ))

        val sourceExpired = env.withDisputeFlag(env.deal(status = 0), 1)
        val notPaidSource = env.finalizedDispute(sourceExpired, result = 2)
        val noDeal = RosenTransactionFactory.noDealMerge(env.indexer, sourceExpired, env.feeInput(), "noDealDispute", 1161, notPaidSource)
        assertRoundTrip(env, noDeal, mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1)), 1 to RosenContextTypes(byteVariables = setOf(0, 1)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)), 4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        ))

        val destinationExpired = env.withDisputeFlag(env.deal(status = 1), 2)
        val notPaidDestination = env.finalizedDispute(destinationExpired, result = 2, kind = 1)
        val payout = RosenTransactionFactory.userPayout(env.indexer, destinationExpired, env.feeInput(), "payoutDispute", 1101, notPaidDestination)
        assertRoundTrip(env, payout, mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)), 4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        ))

        val paidDestination = env.finalizedDispute(destinationExpired, result = 1, kind = 1).let { dispute ->
            dispute.copy(registers = dispute.registers + (9 to BytesValue(digest)))
        }
        val mergeDispute = RosenTransactionFactory.serviceMergeDispute(env.indexer, destinationExpired, paidDestination, env.feeInput(), "mergeDispute", 1011)
        assertRoundTrip(env, mergeDispute, mapOf(
            0 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
            1 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
            2 to RosenContextTypes(setOf(3), setOf(0, 1, 6, 7, 8, 9, 10)),
            3 to RosenContextTypes(byteVariables = setOf(0, 1)), 4 to RosenContextTypes(byteVariables = setOf(0, 1)),
        ))

        val notPaid = env.withRealBoxIds(RosenTransactionFactory.finalizeDispute(env.indexer, voted, null, "finalizeNotPaid", 1200))
        assertRoundTrip(env, notPaid, mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
    }

    @Test
    fun `dissolution survives AppKit signing and sigma serialization`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        env.installPermits()
        val tracker = env.formedPoolWithRealId()
        val quorum = env.quorum(RosenProtocol.dissolveMessage(env.sourcePoolIdBytes(), tracker.id.hexToBytes()))
        val funding = env.feeInput().copy(scriptHash = env.ownerTreeHash(), value = 2_000_000L)
        val transaction = RosenTransactionFactory.dissolvePool(
            env.indexer, env.sourceIdHex, funding, quorum, "dissolveRoundTrip", 1001,
        )
        val types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0)))
        assertTrue(env.verifyDissolve(transaction))
        assertRoundTrip(env, transaction, types)

        val unsigned = RosenAppkitTransactionBuilder(
            env.appkitAdapter(), NetworkType.TESTNET, env.ownerAddress(NetworkType.TESTNET),
        ).build(transaction, types, timestampMs = 1_800_000_000_000L)
        val signed = org.ergoplatform.appkit.ColdErgoClient(
            NetworkType.TESTNET, rosenColdParameters(NetworkType.TESTNET),
        ).execute { context ->
            context.newProverBuilder().withDLogSecret(env.operatorBigInteger(0)).build().sign(unsigned)
        }
        val decoded = ErgoLikeTransactionSerializer.fromBytes(signed.toBytes()) as ErgoLikeTransaction
        assertEquals(signed.id, decoded.id())
        assertTrue(env.indexer.apply(transaction))
        assertTrue(env.sourceIdHex in env.indexer.dissolvedPools)
    }

    private fun assertRoundTrip(
        env: RosenFactoryContractSpec.FactoryEnvironment,
        transaction: ChainTransaction,
        types: Map<Int, RosenContextTypes>,
    ) {
        val builder = RosenAppkitTransactionBuilder(env.appkitAdapter(), NetworkType.TESTNET, env.ownerAddress(NetworkType.TESTNET))
        val unsigned = builder.build(transaction, types, timestampMs = 1_800_000_000_000L)
        val json = unsigned.toJson(true)
        assertTrue(json.contains("inputs") && json.contains("outputs"))
        types.forEach { (inputIndex, contextTypes) ->
            val extension = unsigned.tx.inputs().apply(inputIndex).extension()
            contextTypes.byteVariables.forEach { variable ->
                assertTrue(extension.values().apply(variable.toByte()).value() is Byte)
            }
            contextTypes.longVariables.forEach { variable ->
                assertTrue(extension.values().apply(variable.toByte()).value() is Long)
            }
        }
        val proofs = (0 until unsigned.tx.inputs().size()).map {
            sigma.interpreter.ProverResult(ByteArray(0), unsigned.tx.inputs().apply(it).extension())
        }
        val signed = unsigned.tx.toSigned(p2pgate.contracts.SigmaBridge.indexedSeq(proofs))
        val decoded = ErgoLikeTransactionSerializer.fromBytes(ErgoLikeTransactionSerializer.toBytes(signed)) as ErgoLikeTransaction
        assertEquals(signed.id(), decoded.id())
        assertEquals(unsigned.tx.id(), decoded.id())
        assertEquals(transaction.inputs.size, decoded.inputs().size())
        assertEquals(transaction.dataInputs.size, decoded.dataInputs().size())
        assertEquals(transaction.outputs.size, decoded.outputCandidates().size())
        assertEquals(signed.messageToSign().toHex(), decoded.messageToSign().toHex())
        (0 until decoded.inputs().size()).forEach { index ->
            assertEquals(
                unsigned.tx.inputs().apply(index).extension(),
                decoded.inputs().apply(index).spendingProof().extension(),
            )
        }
        (0 until decoded.outputCandidates().size()).forEach { index ->
            assertEquals(unsigned.tx.outputCandidates().apply(index), decoded.outputCandidates().apply(index))
        }
    }
}
