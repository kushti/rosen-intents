package p2pgate.rosen.operator

import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.nostr.DissolveStamp
import kotlinx.serialization.json.*

class OperatorControlService(
    private val store: OperatorStore,
    private val outbox: ActionOutbox,
    private val approvals: ControlApprovalService,
    private val transactions: ControlTransactionFactory,
    private val executor: TransactionExecutor,
    private val query: OperatorQueryService,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : McpControlPlane {
    override suspend fun execute(tool: String, arguments: JsonObject): JsonElement {
        var success = false
        val result = try {
            executeInternal(tool, arguments).also { success = true }
        } catch (error: Throwable) {
            audit(tool, arguments, error.message ?: error::class.simpleName.orEmpty(), false)
            throw error
        }
        audit(tool, arguments, result.toString(), true)
        return result
    }

    private suspend fun executeInternal(tool: String, arguments: JsonObject): JsonElement = when (tool) {
        "pause_automation" -> {
            store.setAutomationPaused(true)
            query.status().toJson()
        }
        "resume_automation" -> {
            require(arguments["prepare"]?.jsonPrimitive?.booleanOrNull == true) { "resume must use prepare=true" }
            val stateVersion = arguments.stateVersion()
            require(stateVersion == query.status().chainHeight) { "chain state changed since preparation" }
            approvals.prepareResume(stateVersion).toJson()
        }
        "prepare_dispute_action" -> {
            val stateVersion = arguments.stateVersion()
            val dealId = arguments.requiredString("dealId")
            val reportKind = arguments.requiredInt("reportKind")
            when (val type = arguments.requiredString("actionType").uppercase()) {
                "OPEN_DISPUTE" -> {
                    val transaction = transactions.openDispute(dealId, reportKind, stateVersion)
                    prepared(OperatorActionType.OPEN_DISPUTE, transaction, stateVersion, "$type:$dealId:$reportKind:$stateVersion")
                }
                "VOTE" -> {
                    val digest = arguments.requiredString("eventDigest").hexToBytes()
                    val transaction = transactions.vote(dealId, reportKind, digest, stateVersion)
                    prepared(OperatorActionType.VOTE, transaction, stateVersion, "$type:$dealId:$reportKind:${digest.toHex()}:$stateVersion")
                }
                "FINALIZE_DISPUTE" -> {
                    val digest = arguments["paidDigest"]?.jsonPrimitive?.contentOrNull?.hexToBytes()
                    val transaction = transactions.finalizeDispute(dealId, reportKind, digest, stateVersion)
                    prepared(OperatorActionType.FINALIZE_DISPUTE, transaction, stateVersion, "$type:$dealId:$reportKind:${digest?.toHex()}:$stateVersion")
                }
                else -> throw IllegalArgumentException("unknown dispute actionType")
            }
        }
        "prepare_pool_dissolution" -> {
            val stateVersion = arguments.stateVersion()
            val stamps = arguments["stamps"]?.jsonArray?.map {
                Json.decodeFromJsonElement(DissolveStamp.serializer(), it)
            } ?: throw IllegalArgumentException("stamps is required")
            val transaction = transactions.dissolvePool(stamps, stateVersion)
            prepared(OperatorActionType.DISSOLVE_POOL, transaction, stateVersion, transaction.id)
        }
        "sign_pool_dissolution" -> transactions.dissolveStamp(arguments.stateVersion()).let {
            Json.encodeToJsonElement(DissolveStamp.serializer(), it)
        }
        "execute_prepared_action" -> {
            val id = arguments.requiredString("id")
            val hash = arguments.requiredString("requestHash")
            val stateVersion = arguments.stateVersion()
            when (arguments.requiredString("kind")) {
                "resume" -> {
                    approvals.execute(id, hash, stateVersion)
                    store.setAutomationPaused(false)
                    query.status().toJson()
                }
                "outbox" -> {
                    outbox.approve(id, hash, stateVersion)
                    executor.execute(store.findAction(id) ?: error("unknown action")).toJson()
                }
                else -> throw IllegalArgumentException("unknown prepared action kind")
            }
        }
        "cancel_prepared_action" -> {
            val id = arguments.requiredString("id")
            val hash = arguments.requiredString("requestHash")
            when (arguments.requiredString("kind")) {
                "resume" -> approvals.cancel(id, hash).toJson()
                "outbox" -> outbox.cancel(id, hash).toJson()
                else -> throw IllegalArgumentException("unknown prepared action kind")
            }
        }
        "retry_broadcast" -> executor.retry(arguments.requiredString("id")).toJson()
        else -> throw IllegalArgumentException("unknown control tool")
    }

    private fun prepared(type: OperatorActionType, transaction: p2pgate.rosen.offchain.ChainTransaction, stateVersion: Int, key: String) =
        outbox.prepare(type, transaction, stateVersion, key).toJson()

    private fun audit(tool: String, arguments: JsonObject, result: String, success: Boolean) {
        store.recordAudit(AuditRecord(0, "mcp-control", tool, redactText(arguments.toString()), redactText(result), success, clockSeconds()))
    }
}

private fun ActionRecord.toJson(): JsonElement = JsonObject(mapOf(
    "id" to JsonPrimitive(id), "type" to JsonPrimitive(type.name), "state" to JsonPrimitive(state.name),
    "requestHash" to JsonPrimitive(requestHash), "stateVersion" to JsonPrimitive(stateVersion),
    "expiresAt" to JsonPrimitive(expiresAt), "broadcastId" to JsonPrimitive(broadcastId),
))

private fun ControlApproval.toJson(): JsonElement = JsonObject(mapOf(
    "id" to JsonPrimitive(id), "kind" to JsonPrimitive("resume"), "requestHash" to JsonPrimitive(requestHash),
    "stateVersion" to JsonPrimitive(stateVersion), "expiresAt" to JsonPrimitive(expiresAt),
    "executed" to JsonPrimitive(executed), "cancelled" to JsonPrimitive(cancelled),
))

private fun OperatorStatusResponse.toJson(): JsonElement = Json.encodeToJsonElement(this)

private fun JsonObject.requiredString(name: String) = this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    ?: throw IllegalArgumentException("$name is required")
private fun JsonObject.requiredInt(name: String) = this[name]?.jsonPrimitive?.intOrNull ?: throw IllegalArgumentException("$name is required")
private fun JsonObject.requiredLong(name: String) = this[name]?.jsonPrimitive?.longOrNull ?: throw IllegalArgumentException("$name is required")
private fun JsonObject.stateVersion() = requiredInt("stateVersion")
