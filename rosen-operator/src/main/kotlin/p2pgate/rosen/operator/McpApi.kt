package p2pgate.rosen.operator

import java.security.MessageDigest
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*

fun interface McpControlPlane {
    suspend fun execute(tool: String, arguments: JsonObject): JsonElement
}

class DisabledMcpControlPlane : McpControlPlane {
    override suspend fun execute(tool: String, arguments: JsonObject): JsonElement = error("MCP control is disabled")
}

class McpServer(
    private val query: OperatorQueryService,
    private val control: McpControlPlane,
    private val readToken: String,
    private val controlToken: String?,
    private val controlEnabled: Boolean,
    private val metrics: PrometheusMeterRegistry,
) {
    suspend fun handle(request: JsonObject, authorization: String?): JsonObject? {
        val id = request["id"]
        val method = request["method"]?.jsonPrimitive?.contentOrNull ?: return error(id, -32600, "invalid_request")
        if (request["jsonrpc"]?.jsonPrimitive?.contentOrNull != "2.0") return error(id, -32600, "invalid_request")
        if (method == "notifications/initialized") return null
        val controlMethod = method == "tools/call" && request["params"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull in controlTools
        val authorized = if (controlMethod) {
            controlEnabled && tokenMatches(authorization, controlToken)
        } else {
            tokenMatches(authorization, readToken)
        }
        if (!authorized) {
            metrics.counter("rosen_operator_mcp_requests_total", "tool", method, "outcome", "unauthorized").increment()
            return error(id, -32001, if (controlMethod && !controlEnabled) "control_disabled" else "unauthorized")
        }
        return try {
            val result = when (method) {
                "initialize" -> initialize(request["params"]?.jsonObject)
                "ping" -> JsonObject(emptyMap())
                "tools/list" -> JsonObject(mapOf("tools" to JsonArray(toolDefinitions())))
                "tools/call" -> callTool(request["params"]?.jsonObject ?: return error(id, -32602, "missing_params"))
                else -> return error(id, -32601, "method_not_found")
            }
            metrics.counter("rosen_operator_mcp_requests_total", "tool", method, "outcome", "success").increment()
            JsonObject(mapOf("jsonrpc" to JsonPrimitive("2.0"), "id" to (id ?: JsonNull), "result" to result))
        } catch (error: IllegalArgumentException) {
            metrics.counter("rosen_operator_mcp_requests_total", "tool", method, "outcome", "invalid_params").increment()
            error(id, -32602, error.message ?: "invalid_params")
        } catch (error: IllegalStateException) {
            metrics.counter("rosen_operator_mcp_requests_total", "tool", method, "outcome", "rejected").increment()
            error(id, -32003, error.message ?: "rejected")
        } catch (_: Throwable) {
            metrics.counter("rosen_operator_mcp_requests_total", "tool", method, "outcome", "error").increment()
            error(id, -32000, "internal_error")
        }
    }

    private fun initialize(params: JsonObject?): JsonElement {
        val requested = params?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
        val version = if (requested in supportedVersions) requested!! else supportedVersions.first()
        return JsonObject(mapOf(
            "protocolVersion" to JsonPrimitive(version),
            "capabilities" to JsonObject(mapOf("tools" to JsonObject(mapOf("listChanged" to JsonPrimitive(false))))),
            "serverInfo" to JsonObject(mapOf("name" to JsonPrimitive("rosen-operator"), "version" to JsonPrimitive("0.1.0"))),
            "instructions" to JsonPrimitive("Redacted Rosen operator monitoring. Control requires a separate scope and prepared-action confirmation."),
        ))
    }

    private suspend fun callTool(params: JsonObject): JsonElement {
        val name = params["name"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("tool name is required")
        val arguments = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
        val result = when (name) {
            "get_operator_status" -> query.status().toJson()
            "get_pool_state" -> query.poolState().toJson()
            "get_deal_state" -> {
                val found = query.dealState(arguments.requiredString("dealId"))
                JsonObject(mapOf("found" to JsonPrimitive(found != null), "deal" to (found?.toJson() ?: JsonNull)))
            }
            "get_quorum_status" -> query.quorum(arguments.requiredString("dealId"), arguments["reportKind"]?.jsonPrimitive?.intOrNull).toJson()
            "list_watches" -> JsonObject(mapOf("watches" to JsonArray(query.watches(arguments.limit(), arguments.offset()).map { it.toJson() })))
            "list_actions" -> JsonObject(mapOf("actions" to JsonArray(query.actions(arguments.limit(), arguments.offset()).map { it.toJson() })))
            "get_action" -> {
                val found = query.action(arguments.requiredString("id"))
                JsonObject(mapOf("found" to JsonPrimitive(found != null), "action" to (found?.toJson() ?: JsonNull)))
            }
            "get_trace" -> {
                val found = query.trace(arguments.requiredString("traceId"))
                JsonObject(mapOf("found" to JsonPrimitive(found != null), "trace" to (found?.toJson() ?: JsonNull)))
            }
            "list_recent_errors" -> JsonObject(mapOf("errors" to JsonArray(query.recentErrors(arguments.limit()).map { it.toJson() })))
            in controlTools -> control.execute(name, arguments)
            else -> throw IllegalArgumentException("unknown_tool")
        }
        val text = json.encodeToString(JsonElement.serializer(), result)
        return JsonObject(mapOf(
            "content" to JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(text))))),
            "structuredContent" to result,
            "isError" to JsonPrimitive(false),
        ))
    }

    private fun toolDefinitions(): List<JsonElement> {
        val definitions = mutableListOf(
            tool("get_operator_status", "Get redacted operator health, sync, watch, and action status"),
            tool("get_pool_state", "Get the configured Rosen pool formation and permit state"),
            tool("get_deal_state", "Get a tracked deal and dispute summary", mapOf("dealId" to stringSchema()), listOf("dealId")),
            tool("get_quorum_status", "Get stamp quorum progress for a deal", mapOf("dealId" to stringSchema(), "reportKind" to integerSchema()), listOf("dealId")),
            tool("list_watches", "List redacted foreign-chain watches", paginationSchemas()),
            tool("list_actions", "List transaction outbox actions", paginationSchemas()),
            tool("get_action", "Get one outbox action", mapOf("id" to stringSchema()), listOf("id")),
            tool("get_trace", "Get a redacted protocol trace", mapOf("traceId" to stringSchema()), listOf("traceId")),
            tool("list_recent_errors", "List recent redacted operational errors", mapOf("limit" to integerSchema())),
        )
        if (controlEnabled) definitions += controlDefinitions()
        return definitions
    }

    private fun controlDefinitions() = listOf(
        tool("pause_automation", "Immediately pause new signatures and broadcasts"),
        tool("resume_automation", "Prepare resuming automation", mapOf("prepare" to booleanSchema(), "stateVersion" to integerSchema()), listOf("prepare", "stateVersion")),
        tool("prepare_dispute_action", "Prepare a tracked dispute transition", mapOf("actionType" to stringSchema(), "dealId" to stringSchema(), "reportKind" to integerSchema(), "stateVersion" to integerSchema(), "eventDigest" to stringSchema(), "paidDigest" to stringSchema()), listOf("actionType", "dealId", "reportKind", "stateVersion")),
        tool("sign_pool_dissolution", "Sign the current tracker for explicit pool dissolution", mapOf("stateVersion" to integerSchema()), listOf("stateVersion")),
        tool("prepare_pool_dissolution", "Prepare pool dissolution from five operator stamps", mapOf("stateVersion" to integerSchema(), "stamps" to JsonObject(mapOf("type" to JsonPrimitive("array")))), listOf("stateVersion", "stamps")),
        tool("execute_prepared_action", "Execute an exact prepared action", mapOf("kind" to stringSchema(), "id" to stringSchema(), "requestHash" to stringSchema(), "stateVersion" to integerSchema()), listOf("kind", "id", "requestHash", "stateVersion")),
        tool("cancel_prepared_action", "Cancel an unbroadcast prepared action", mapOf("kind" to stringSchema(), "id" to stringSchema(), "requestHash" to stringSchema()), listOf("kind", "id", "requestHash")),
        tool("retry_broadcast", "Retry the exact already-signed transaction", mapOf("id" to stringSchema()), listOf("id")),
    )

    companion object {
        private val json = Json
        private val supportedVersions = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        private val controlTools = setOf(
            "pause_automation", "resume_automation", "prepare_dispute_action",
            "sign_pool_dissolution", "prepare_pool_dissolution",
            "execute_prepared_action", "cancel_prepared_action", "retry_broadcast",
        )

        private fun error(id: JsonElement?, code: Int, message: String) = JsonObject(mapOf(
            "jsonrpc" to JsonPrimitive("2.0"), "id" to (id ?: JsonNull),
            "error" to JsonObject(mapOf("code" to JsonPrimitive(code), "message" to JsonPrimitive(message))),
        ))

        private fun tokenMatches(actual: String?, expected: String?): Boolean {
            if (expected == null) return false
            return MessageDigest.isEqual(actual.orEmpty().encodeToByteArray(), "Bearer $expected".encodeToByteArray())
        }

        private inline fun <reified T> T.toJson(): JsonElement = json.encodeToJsonElement(this)
        private fun JsonObject.requiredString(name: String) = this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("$name is required")
        private fun JsonObject.limit() = (this["limit"]?.jsonPrimitive?.intOrNull ?: 50).coerceIn(1, 100)
        private fun JsonObject.offset() = (this["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
        private fun paginationSchemas() = mapOf("limit" to integerSchema(), "offset" to integerSchema())
        private fun stringSchema() = JsonObject(mapOf("type" to JsonPrimitive("string")))
        private fun integerSchema() = JsonObject(mapOf("type" to JsonPrimitive("integer"), "format" to JsonPrimitive("int64")))
        private fun booleanSchema() = JsonObject(mapOf("type" to JsonPrimitive("boolean")))
        private fun tool(name: String, description: String, properties: Map<String, JsonObject> = emptyMap(), required: List<String> = emptyList()) = JsonObject(mapOf(
            "name" to JsonPrimitive(name),
            "description" to JsonPrimitive(description),
            "inputSchema" to JsonObject(mapOf(
                "type" to JsonPrimitive("object"),
                "properties" to JsonObject(properties),
                "required" to JsonArray(required.map(::JsonPrimitive)),
                "additionalProperties" to JsonPrimitive(false),
            )),
        ))
    }
}

fun Application.mcpApi(server: McpServer) {
    if (pluginOrNull(ContentNegotiation) == null) install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    routing {
        post("/mcp") {
            val contentLength = call.request.headers["Content-Length"]?.toLongOrNull()
            if (contentLength != null && contentLength > 262_144) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val body = call.receiveText()
            if (body.encodeToByteArray().size > 262_144) {
                call.respond(HttpStatusCode.PayloadTooLarge)
                return@post
            }
            val request = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
            if (request == null) {
                call.respondText("""{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"parse_error"}}""", io.ktor.http.ContentType.Application.Json)
                return@post
            }
            val response = withTimeout(10_000) { server.handle(request, call.request.headers["Authorization"]) }
            if (response != null) call.respond(response) else call.respond(HttpStatusCode.Accepted)
        }
    }
}
