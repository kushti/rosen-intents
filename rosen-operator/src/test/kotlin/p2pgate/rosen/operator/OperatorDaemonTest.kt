package p2pgate.rosen.operator

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import java.math.BigInteger
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.evidence.EvidenceWatch
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.DissolveStamp
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger

private val SOURCE_DIGEST = "09".repeat(32)
private val DESTINATION_DIGEST = "0a".repeat(32)

class OperatorDaemonTest {
    @Test
    fun `automation votes in the last block of the voting period and finalizes in the next one`() = runTest {
        assertEquals(listOf("VOTE:0:$SOURCE_DIGEST"), automaticActions(lastHeight = 1079))
        assertEquals(listOf("FINALIZE_DISPUTE:0:null"), automaticActions(lastHeight = 1080))
    }

    @Test
    fun `automation votes only with the payment that the dispute is about`() = runTest {
        val source = SOURCE_DIGEST
        val destination = DESTINATION_DIGEST
        // Only the source payment is signed: a destination dispute of the same deal and pool gets no vote.
        assertEquals(emptyList(), automaticActions(1000, listOf(TestDispute(1)), mapOf(0 to source)))
        assertEquals(listOf("VOTE:1:$destination"), automaticActions(1000, listOf(TestDispute(1)), mapOf(0 to source, 1 to destination)))
        assertEquals(
            listOf("VOTE:0:$source", "VOTE:1:$destination"),
            automaticActions(1000, listOf(TestDispute(0), TestDispute(1)), mapOf(0 to source, 1 to destination)).sorted(),
        )
        // Votes that were given with the source payment before stay in the box, but no more are added and four are no quorum.
        val sourceVotes = TestDispute(1, voteDigest = source, votes = 4)
        assertEquals(listOf("VOTE:1:$destination"), automaticActions(1000, listOf(sourceVotes), mapOf(0 to source, 1 to destination)))
        // A finalized dispute that is tracked first does not hide the open one.
        assertEquals(listOf("VOTE:1:$destination"), automaticActions(1000, listOf(TestDispute(0, result = 1), TestDispute(1)), mapOf(0 to source, 1 to destination)))
    }

    @Test
    fun `automation finalizes the dispute that has the quorum`() = runTest {
        val disputes = listOf(TestDispute(0, voteDigest = SOURCE_DIGEST, votes = 4), TestDispute(1, voteDigest = DESTINATION_DIGEST, votes = 5))
        assertEquals(listOf("FINALIZE_DISPUTE:1:$DESTINATION_DIGEST"), automaticActions(1000, disputes, emptyMap()))
        val finalized = listOf(TestDispute(0, result = 1, voteDigest = SOURCE_DIGEST, votes = 5), TestDispute(1))
        assertEquals(listOf("FINALIZE_DISPUTE:1:null"), automaticActions(1080, finalized, emptyMap()))
    }

    private class TestDispute(val reportKind: Int, val result: Long = 0, val voteDigest: String = "", val votes: Int = 0)

    /** Executed actions of one automation round, as type, report kind and digest. The voting deadline is at height 1080. */
    private fun TestScope.automaticActions(
        lastHeight: Int,
        disputes: List<TestDispute> = listOf(TestDispute(0)),
        signedDigests: Map<Int, String> = mapOf(0 to SOURCE_DIGEST),
    ): List<String> {
        val poolId = "01".repeat(32)
        val dealId = "05".repeat(32)
        val boxes = disputes.map {
            RosenBox(
                "dispute-${it.reportKind}", "dispute", 1_000_000, 900, listOf(RosenToken("02".repeat(32), 1)),
                mapOf(
                    6 to LongsValue(listOf(900, 1080, it.reportKind.toLong(), it.result, 0)),
                    7 to BytesListValue(listOf(poolId.hexToBytes(), dealId.hexToBytes())),
                    8 to BytesListValue(List(8) { slot -> if (slot in 1..it.votes) it.voteDigest.hexToBytes() else ByteArray(0) }),
                ),
            )
        }
        val store = InMemoryOperatorStore()
        store.recordBlock(
            ChainBlock("block", "parent", lastHeight, emptyList()),
            RosenIndexerSnapshot(emptyMap(), emptyMap(), emptyMap(), boxes.associate { it.id to TrackedDispute(it) }, emptyMap(), lastHeight),
        )
        val watches = InMemoryEvidenceWatchStore()
        signedDigests.forEach { (reportKind, digest) ->
            watches.register(EvidenceWatch(
                "monero", dealId, ByteArray(0), "address", ByteArray(32), ByteArray(32), reportKind, 1uL, Long.MAX_VALUE, 10,
                status = EvidenceWatchStatus.SIGNED, eventDigest = digest,
            ))
        }
        val chain = object : ErgoChainGateway {
            override suspend fun fullHeight() = lastHeight
            override suspend fun headerIdAt(height: Int) = "block"
            override suspend fun blockAt(height: Int) = error("no new block")
        }
        val transactions = object : ControlTransactionFactory {
            override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int) = error("not automatic")
            override suspend fun vote(dealId: String, reportKind: Int, eventDigest: ByteArray, stateVersion: Int) =
                operatorEmptyTransaction(stateVersion + 1, "$reportKind:${eventDigest.toHex()}")
            override suspend fun finalizeDispute(dealId: String, reportKind: Int, paidDigest: ByteArray?, stateVersion: Int) =
                operatorEmptyTransaction(stateVersion + 1, "$reportKind:${paidDigest?.toHex()}")
            override suspend fun dissolveStamp(stateVersion: Int) = error("not automatic")
            override suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int) = error("not automatic")
        }
        val actions = mutableListOf<String>()
        val executor = object : TransactionExecutor {
            override suspend fun execute(action: ActionRecord) = action.also { actions += "${it.type}:${it.transaction.id}" }
            override suspend fun retry(actionId: String) = error("not automatic")
        }
        val indexer = RosenIndexer(operatorTestManifest())
        val runtime = OperatorRuntimeState("04".repeat(32), poolId, 0, setOf(OperatorRole.ATTESTATION), readOnly = false, relaysRequired = 0)
        val gateway = NostrGateway(emptyList(), worker = { _, _ -> })
        val nostr = OperatorNostrWorker(
            emptyList(), gateway, PrivateNostrMessenger(gateway, BigInteger.ONE), BigInteger.ONE, store, runtime, indexer, null, null,
        )
        OperatorDaemon(
            OperatorConfig.fromEnv(OperatorConfigTest().requiredEnv() + ("ROSEN_ROLES" to "attestation")), indexer, store, runtime,
            ChainSynchronizer(indexer, store, chain, 1, 100), RosenErgoNode("http://node", HttpClient(MockEngine { respondOk() })), nostr,
            watches, null, transactions, ActionOutbox(store, approvalExpirySeconds = 60), executor, ByteArray(33),
        ).start(backgroundScope)
        runCurrent()
        return actions
    }
}
