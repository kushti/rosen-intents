package p2pgate.rosen.operator

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.nostr.DissolveStamp

class OperatorControlServiceTest {
    @Test
    fun `pause resume and prepared execution enforce state and audit every call`() = runTest {
        val store = InMemoryOperatorStore()
        val runtime = OperatorRuntimeState("04".repeat(32), "01".repeat(32), 0, setOf(OperatorRole.ATTESTATION), false, 1).apply {
            chainHeight = 10
            nodeHeight = 10
            ergoNodeUp = true
            relaysUp = 1
        }
        val query = OperatorQueryService(RosenIndexer(operatorTestManifest()), store, runtime, null, null)
        val outbox = ActionOutbox(store, 300) { 100 }
        val transaction = operatorEmptyTransaction(10)
        val factory = object : ControlTransactionFactory {
            override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int) = transaction
            override suspend fun vote(dealId: String, reportKind: Int, eventDigest: ByteArray, stateVersion: Int) = transaction
            override suspend fun finalizeDispute(dealId: String, reportKind: Int, paidDigest: ByteArray?, stateVersion: Int) = transaction
            override suspend fun dissolveStamp(stateVersion: Int) = DissolveStamp("04".repeat(32), "01".repeat(32), "02".repeat(32), 0, "aa")
            override suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int) = transaction
        }
        val executor = object : TransactionExecutor {
            var executions = 0
            override suspend fun execute(action: ActionRecord): ActionRecord {
                executions++
                return action.copy(state = OutboxState.BROADCAST)
            }
            override suspend fun retry(actionId: String): ActionRecord = error("not used")
        }
        val control = OperatorControlService(
            store, outbox, ControlApprovalService(store, 300) { 100 }, factory, executor, query,
        )

        control.execute("pause_automation", JsonObject(emptyMap()))
        assertTrue(store.isAutomationPaused())
        val resume = control.execute("resume_automation", args("prepare" to JsonPrimitive(true), "stateVersion" to JsonPrimitive(10)))
        val approvalId = resume.jsonObject.getValue("id").jsonPrimitive.content
        val approvalHash = resume.jsonObject.getValue("requestHash").jsonPrimitive.content
        assertFailsWith<IllegalArgumentException> {
            control.execute("execute_prepared_action", args(
                "kind" to JsonPrimitive("resume"), "id" to JsonPrimitive(approvalId),
                "requestHash" to JsonPrimitive(approvalHash), "stateVersion" to JsonPrimitive(11),
            ))
        }
        control.execute("execute_prepared_action", args(
            "kind" to JsonPrimitive("resume"), "id" to JsonPrimitive(approvalId),
            "requestHash" to JsonPrimitive(approvalHash), "stateVersion" to JsonPrimitive(10),
        ))
        assertFalse(store.isAutomationPaused())

        assertFailsWith<IllegalArgumentException> {
            control.execute("prepare_top_up", args("amountNanoErg" to JsonPrimitive(1000), "stateVersion" to JsonPrimitive(10)))
        }
        val stamp = control.execute("sign_pool_dissolution", args("stateVersion" to JsonPrimitive(10)))
        val dissolutionArgs = JsonObject(mapOf(
            "stateVersion" to JsonPrimitive(10),
            "stamps" to JsonArray(List(5) { stamp }),
        ))
        val dissolution = control.execute("prepare_pool_dissolution", dissolutionArgs)
        assertEquals("DISSOLVE_POOL", dissolution.jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(
            dissolution.jsonObject.getValue("id").jsonPrimitive.content,
            control.execute("prepare_pool_dissolution", dissolutionArgs).jsonObject.getValue("id").jsonPrimitive.content,
        )
        control.execute("cancel_prepared_action", args(
            "kind" to JsonPrimitive("outbox"),
            "id" to JsonPrimitive(dissolution.jsonObject.getValue("id").jsonPrimitive.content),
            "requestHash" to JsonPrimitive(dissolution.jsonObject.getValue("requestHash").jsonPrimitive.content),
        ))
        assertFailsWith<IllegalArgumentException> {
            control.execute("prepare_dispute_action", args(
                "actionType" to JsonPrimitive("VOTE"), "dealId" to JsonPrimitive("deal"),
                "eventDigest" to JsonPrimitive("aa".repeat(32)), "stateVersion" to JsonPrimitive(10),
            ))
        }
        val prepared = control.execute("prepare_dispute_action", args(
            "actionType" to JsonPrimitive("VOTE"), "dealId" to JsonPrimitive("deal"), "reportKind" to JsonPrimitive(1),
            "eventDigest" to JsonPrimitive("aa".repeat(32)), "stateVersion" to JsonPrimitive(10),
        ))
        val actionId = prepared.jsonObject.getValue("id").jsonPrimitive.content
        val actionHash = prepared.jsonObject.getValue("requestHash").jsonPrimitive.content
        control.execute("execute_prepared_action", args(
            "kind" to JsonPrimitive("outbox"), "id" to JsonPrimitive(actionId),
            "requestHash" to JsonPrimitive(actionHash), "stateVersion" to JsonPrimitive(10),
        ))
        assertEquals(1, executor.executions)
        assertTrue(store.recentAudit(20).any { it.tool == "pause_automation" && it.success })
        assertTrue(store.recentAudit(20).any { !it.success })
    }

    private fun args(vararg values: Pair<String, JsonPrimitive>) = JsonObject(values.toMap())
}
