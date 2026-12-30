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

class OperatorDaemonTest {
    @Test
    fun `automation votes in the last block of the voting period and finalizes in the next one`() = runTest {
        assertEquals(listOf(OperatorActionType.VOTE), automaticActions(lastHeight = 1079))
        assertEquals(listOf(OperatorActionType.FINALIZE_DISPUTE), automaticActions(lastHeight = 1080))
    }

    /** Actions of one automation round for a dispute with its voting deadline at height 1080. */
    private fun TestScope.automaticActions(lastHeight: Int): List<OperatorActionType> {
        val poolId = "01".repeat(32)
        val dealId = "05".repeat(32)
        val dispute = RosenBox(
            "dispute", "dispute", 1_000_000, 900, listOf(RosenToken("02".repeat(32), 1)),
            mapOf(
                6 to LongsValue(listOf(900, 1080, 0, 0, 0)), 7 to BytesListValue(listOf(poolId.hexToBytes(), dealId.hexToBytes())),
                8 to BytesListValue(List(8) { ByteArray(0) }),
            ),
        )
        val store = InMemoryOperatorStore()
        store.recordBlock(
            ChainBlock("block", "parent", lastHeight, emptyList()),
            RosenIndexerSnapshot(emptyMap(), emptyMap(), emptyMap(), mapOf(dispute.id to TrackedDispute(dispute)), emptyMap(), lastHeight),
        )
        val watches = InMemoryEvidenceWatchStore()
        watches.register(EvidenceWatch(
            "monero", dealId, ByteArray(0), "address", ByteArray(32), ByteArray(32), 0, 1uL, Long.MAX_VALUE, 10,
            status = EvidenceWatchStatus.SIGNED, eventDigest = "09".repeat(32),
        ))
        val chain = object : ErgoChainGateway {
            override suspend fun fullHeight() = lastHeight
            override suspend fun headerIdAt(height: Int) = "block"
            override suspend fun blockAt(height: Int) = error("no new block")
        }
        val transactions = object : ControlTransactionFactory {
            override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int) = error("not automatic")
            override suspend fun vote(dealId: String, eventDigest: ByteArray, stateVersion: Int) = operatorEmptyTransaction(stateVersion + 1)
            override suspend fun finalizeDispute(dealId: String, paidDigest: ByteArray?, stateVersion: Int) = operatorEmptyTransaction(stateVersion + 1)
            override suspend fun dissolveStamp(stateVersion: Int) = error("not automatic")
            override suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int) = error("not automatic")
        }
        val actions = mutableListOf<OperatorActionType>()
        val executor = object : TransactionExecutor {
            override suspend fun execute(action: ActionRecord) = action.also { actions += it.type }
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
