package p2pgate.rosen.operator

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.RosenIndexer

class PostgresOperatorStoreTest {
    private lateinit var postgres: EmbeddedPostgres
    private lateinit var jdbcUrl: String

    @BeforeTest
    fun startDatabase() {
        postgres = EmbeddedPostgres.builder().start()
        jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
    }

    @AfterTest
    fun stopDatabase() {
        postgres.close()
    }

    @Test
    fun `chain outbox approvals and audit survive restart and rollback`() {
        val manifest = operatorTestManifest()
        val indexer = RosenIndexer(manifest)
        val genesis = operatorPoolGenesis(manifest)
        indexer.apply(genesis)
        val snapshot1 = indexer.snapshot()
        val tx2 = operatorEmptyTransaction(2)
        indexer.apply(tx2)
        val snapshot2 = indexer.snapshot()
        val action = ActionRecord(
            "action", OperatorActionType.VOTE, OutboxState.PREPARED, genesis, "hash", 1, 1000,
            signedBytes = "bytes", signedJson = "json", createdAt = 10, updatedAt = 10,
        )
        PostgresOperatorStore(jdbcUrl).use { store ->
            store.recordBlock(operatorBlock(1, "b1", "parent", listOf(genesis)), snapshot1)
            store.recordBlock(operatorBlock(2, "b2", "b1", listOf(tx2)), snapshot2)
            assertEquals("b2", store.cursorHeaderId())
            assertEquals(1, store.journalAfter(1).size)
            assertTrue(store.recordNostrOutcome("event", "processed"))
            assertFalse(store.recordNostrOutcome("event", "processed"))
            store.setAutomationPaused(true)
            store.insertAction(action)
            assertEquals(setOf("funding"), store.conflictingActiveInputs(setOf("funding")))
            store.updateAction(action.copy(state = OutboxState.CANCELLED))
            store.insertAction(action.copy(id = "second"))
            store.insertAction(action.copy(id = "signed-action", state = OutboxState.SIGNED, transaction = operatorEmptyTransaction(2, "tx-signed"), broadcastId = "tx-signed", createdAt = 11))
            store.insertAction(action.copy(id = "broadcast-action", state = OutboxState.BROADCAST, transaction = operatorEmptyTransaction(2, "tx-broadcast"), broadcastId = "tx-broadcast", createdAt = 12))
            store.insertAction(action.copy(id = "approved-action", state = OutboxState.APPROVED, transaction = operatorEmptyTransaction(2, "tx-approved"), createdAt = 10))
            assertEquals(listOf("broadcast-action", "signed-action", "approved-action", "second"), store.unsettledActions().map(ActionRecord::id))
            store.insertControlApproval(ControlApproval("approval", ControlApprovalKind.RESUME_AUTOMATION, "resume-hash", 1, 1000, createdAt = 10))
            store.updateControlApproval(store.findControlApproval("approval")!!.copy(executed = true))
            store.recordAudit(AuditRecord(0, "test", "tool", "{}", "ok", true, 10))
            store.rollbackTo(1, snapshot1)
            assertEquals("b1", store.cursorHeaderId())
            assertTrue(store.journalAfter(1).isEmpty())
        }
        PostgresOperatorStore(jdbcUrl).use { store ->
            assertTrue(store.isAutomationPaused())
            assertEquals("processed", store.nostrOutcome("event"))
            assertEquals("json", store.findAction("action")?.signedJson)
            assertEquals(listOf("broadcast-action", "signed-action", "approved-action", "second"), store.unsettledActions().map(ActionRecord::id))
            assertTrue(store.findControlApproval("approval")!!.executed)
            assertEquals(1, store.recentAudit(10).size)
            assertNotNull(store.latestSnapshot())
        }
    }
}
