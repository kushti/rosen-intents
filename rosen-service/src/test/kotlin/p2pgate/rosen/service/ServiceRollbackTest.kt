package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenIndexerSnapshot
import p2pgate.rosen.offchain.RosenRuntimeContracts
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.operator.liveManifest
import sigmastate.crypto.DLogProtocol

class ServiceRollbackTest {
    private val key = DLogProtocol.DLogProverInput(serviceOwner).publicImage()
    private val fundingTree = SigmaBridge.p2pkTree(key)
    private val funding = box("f1", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 102)
    private var bestHeader = "unknown"

    @Test
    fun `rollback cannot be lost between reading the journal and confirming`() = runBlocking {
        checkConcurrentRollback(InMemoryServiceStore()) { it }
        val postgres = EmbeddedPostgres.builder().start()
        try {
            val jdbc = postgres.getJdbcUrl("postgres", "postgres")
            checkConcurrentRollback(PostgresServiceStore(jdbc)) { store ->
                store.close()
                PostgresServiceStore(jdbc)
            }
        } finally {
            postgres.close()
        }
    }

    @Test
    fun `failed action with a rolled back input releases its boxes once the journal reaches the node tip`() = runBlocking {
        val store = InMemoryServiceStore()
        val dispute = box("d6", "dispute", 101)
        val action = action(dispute, funding)
        store.insertAction(action)
        store.recordBlock(block("block-100", 100), null)
        store.recordBlock(block("block-101", 101, dispute), null)
        withExecutor(store) { executor ->
            bestHeader = "block-101"
            assertEquals(ServiceOutboxState.FAILED, executor.reconcile(action).state)

            // The block that created the dispute box is replaced. The node is one block ahead of the journal.
            store.rollbackTo(100, serviceTestIndexer(100).snapshot())
            bestHeader = "block-101b"
            assertEquals(ServiceOutboxState.FAILED, executor.reconcile(store.action(action.id)!!).state)

            store.recordBlock(block("block-101b", 101), null)
            val released = executor.reconcile(store.action(action.id)!!)
            assertEquals(ServiceOutboxState.REORGED, released.state)
            assertEquals("not_on_canonical_chain", released.error)
            assertTrue(store.conflictingActiveInputs(setOf(dispute.id, funding.id)).isEmpty())
        }
    }

    private suspend fun checkConcurrentRollback(inner: ServiceStore, reopen: (ServiceStore) -> ServiceStore) {
        val action = action(box("d6", "dispute", 99), funding).copy(state = ServiceOutboxState.BROADCAST)
        inner.insertAction(action)
        inner.recordBlock(block("block-100", 100), null)
        val confirming = ChainBlock("block-101", "block-100", 101, listOf(action.transaction.copy(id = action.broadcastId!!, height = 101)))
        inner.recordBlock(confirming, null)
        val snapshot = serviceTestIndexer(100).snapshot()

        // Both journal writes of the store itself take the lock that reconciliation holds.
        assertWaitsForStoreLock(inner, "rollbackTo") { inner.rollbackTo(101, serviceTestIndexer(101).snapshot()) }
        assertWaitsForStoreLock(inner, "recordBlock") { inner.recordBlock(confirming, null) }

        val store = RollbackDuringRead(inner, action.broadcastId, snapshot)
        withExecutor(store) { executor ->
            executor.reconcile(action)
            store.rollback!!.join()
        }
        val restored = reopen(inner)
        try {
            assertEquals(100, restored.cursorHeight())
            assertEquals(ServiceOutboxState.BROADCAST, restored.action(action.id)?.state)
        } finally {
            restored.close()
        }
    }

    private fun assertWaitsForStoreLock(store: ServiceStore, name: String, write: () -> Unit) {
        val blocked = thread(start = false) { write() }
        synchronized(store) {
            blocked.start()
            blocked.join(300)
            assertTrue(blocked.isAlive, "$name did not wait for the store lock")
        }
        blocked.join()
    }

    /** Starts a rollback as soon as reconciliation has seen the transaction, and gives it time to finish first. */
    private class RollbackDuringRead(
        private val inner: ServiceStore,
        private val transactionId: String,
        private val snapshot: RosenIndexerSnapshot,
    ) : ServiceStore by inner {
        var rollback: Thread? = null

        override fun journalAfter(height: Int): List<ChainTransaction> {
            val journal = inner.journalAfter(height)
            if (rollback == null && journal.any { it.id == transactionId }) {
                rollback = thread { rollbackTo(100, snapshot) }.also { it.join(500) }
            }
            return journal
        }

        @Synchronized
        override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) = inner.rollbackTo(height, snapshot)

        override fun close() = Unit
    }

    private fun box(byte: String, scriptHash: String, height: Int) =
        RosenBox(byte.repeat(32), scriptHash, 3_000_000, height, emptyList(), emptyMap(), "bc".repeat(32), 0)

    private fun block(id: String, height: Int, vararg outputs: RosenBox) = ChainBlock(
        id, "block-${height - 1}", height, listOf(ChainTransaction("tx-$id", height, emptyList(), emptyList(), outputs.toList())),
    )

    private fun action(vararg inputs: RosenBox) = ServiceActionRecord(
        "11".repeat(32), "12".repeat(32), ServiceActionType.FINALIZE_DISPUTE, state = ServiceOutboxState.FAILED,
        transaction = ChainTransaction("model", 102, inputs.toList(), emptyList(), emptyList()), requestHash = "13".repeat(32),
        stateVersion = 101, signedJson = "{}", broadcastId = "ab".repeat(32), createdAt = 100, updatedAt = 100,
    )

    private suspend fun withExecutor(store: ServiceStore, block: suspend (ServiceTransactionExecutor) -> Unit) {
        val client = HttpClient(MockEngine { request ->
            when (request.url.encodedPath) {
                "/info" -> respond("""{"bestFullHeaderId":"$bestHeader"}""")
                "/transactions" -> respond("invalid transaction", HttpStatusCode.BadRequest)
                else -> respond("missing", HttpStatusCode.NotFound)
            }
        })
        RosenErgoNode("http://node", client).use { node ->
            val manifest = liveManifest(
                "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45",
                "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b",
                "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c",
                "ee".repeat(32), Address.fromSigmaBoolean(key, NetworkType.MAINNET).toString(),
                (1..7).map { "0$it".repeat(32) },
            )
            block(AppkitServiceTransactionExecutor(
                store, RosenRuntimeContracts(manifest, "mainnet"), "mainnet", fundingTree, node, serviceOwner, serviceTestIndexer(),
            ))
        }
    }
}
