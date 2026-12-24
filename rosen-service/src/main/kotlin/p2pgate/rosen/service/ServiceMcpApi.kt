package p2pgate.rosen.service

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import p2pgate.rosen.offchain.hexToBytes
import kotlinx.serialization.json.longOrNull
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.toHex

class ServiceMcpServer(
    private val application: RosenServiceApplication,
    private val handler: ServiceRequestHandler,
    private val readToken: String,
    private val writeToken: String,
    private val metrics: PrometheusMeterRegistry,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val random = SecureRandom()

    suspend fun handle(request: JsonObject, authorization: String?): JsonObject? {
        val id = request["id"]
        val method = request["method"]?.jsonPrimitive?.contentOrNull ?: return error(id, -32600, "invalid_request")
        if (request["jsonrpc"]?.jsonPrimitive?.contentOrNull != "2.0") return error(id, -32600, "invalid_request")
        if (method == "notifications/initialized") return null
        val tool = request["params"]?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull
        val write = method == "tools/call" && tool in writeTools
        if (!tokenMatches(authorization, if (write) writeToken else readToken)) {
            metrics.counter("rosen_service_mcp_requests_total", "method", method, "outcome", "unauthorized").increment()
            return error(id, -32001, "unauthorized")
        }
        return try {
            val result = when (method) {
                "initialize" -> initialize(request["params"]?.jsonObject)
                "ping" -> JsonObject(emptyMap())
                "tools/list" -> JsonObject(mapOf("tools" to JsonArray(toolDefinitions())))
                "tools/call" -> callTool(request["params"]?.jsonObject ?: return error(id, -32602, "missing_params"))
                else -> return error(id, -32601, "method_not_found")
            }
            metrics.counter("rosen_service_mcp_requests_total", "method", method, "outcome", "success").increment()
            JsonObject(mapOf("jsonrpc" to JsonPrimitive("2.0"), "id" to (id ?: JsonNull), "result" to result))
        } catch (error: IllegalArgumentException) {
            metrics.counter("rosen_service_mcp_requests_total", "method", method, "outcome", "invalid_params").increment()
            error(id, -32602, publicMessage(error))
        } catch (error: IllegalStateException) {
            metrics.counter("rosen_service_mcp_requests_total", "method", method, "outcome", "rejected").increment()
            error(id, -32003, publicMessage(error))
        } catch (_: Throwable) {
            metrics.counter("rosen_service_mcp_requests_total", "method", method, "outcome", "error").increment()
            error(id, -32000, "internal_error")
        }
    }

    private suspend fun callTool(params: JsonObject): JsonElement {
        val name = params["name"]?.jsonPrimitive?.contentOrNull ?: throw IllegalArgumentException("tool name is required")
        val arguments = params["arguments"]?.jsonObject ?: JsonObject(emptyMap())
        val result = when (name) {
            "get_service_catalog" -> json.encodeToJsonElement(application.catalog())
            "get_service_status" -> json.encodeToJsonElement(application.status())
            "get_deal_status" -> json.encodeToJsonElement(application.dealStatus(arguments.requiredString("dealId")))
            "get_deal_certificate" -> json.encodeToJsonElement(application.certificate(arguments.requiredString("dealId")))
            "get_service_action" -> json.encodeToJsonElement(application.action(arguments.requiredString("id")))
            "request_quote" -> write("quotes", MessageTypes.QUOTE_REQUEST, arguments, arguments.body<QuoteRequestBody>())
            "accept_quote" -> write("sign", MessageTypes.DEAL_PROPOSAL, arguments, arguments.body<AcceptQuoteBody>())
            "submit_payment_proof" -> write("proofs", MessageTypes.PAYMENT_STAMP_REQUEST, arguments, arguments.body<PaymentProofBody>())
            "request_deal_action" -> write("actions", ServiceRequestHandler.SERVICE_ACTION_REQUEST, arguments, arguments.body<ServiceActionRequestBody>())
            else -> throw IllegalArgumentException("unknown_tool")
        }
        return JsonObject(mapOf(
            "content" to JsonArray(listOf(JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive(result.toString()))))),
            "structuredContent" to result,
            "isError" to JsonPrimitive(false),
        ))
    }

    private suspend inline fun <reified T> write(operation: String, type: String, arguments: JsonObject, body: T): JsonElement {
        val now = clockSeconds()
        val envelope = ProtocolEnvelope.create(
            application.catalog().deploymentId,
            arguments.optionalId("traceId") ?: randomId(),
            arguments.optionalId("requestId") ?: randomId(),
            type,
            json.encodeToJsonElement(body).jsonObject,
            arguments["sender"]?.jsonPrimitive?.contentOrNull ?: "mcp-agent",
            now,
            now + 300,
        )
        return handler.handle("mcp-write", operation, envelope).body
    }

    private fun initialize(params: JsonObject?): JsonElement {
        val requested = params?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
        val version = if (requested in supportedVersions) requested!! else supportedVersions.first()
        return JsonObject(mapOf(
            "protocolVersion" to JsonPrimitive(version),
            "capabilities" to JsonObject(mapOf("tools" to JsonObject(mapOf("listChanged" to JsonPrimitive(false))))),
            "serverInfo" to JsonObject(mapOf("name" to JsonPrimitive("rosen-swap-service"), "version" to JsonPrimitive("0.1.0"))),
            "instructions" to JsonPrimitive("Rosen swap service for payment bots. Foreign-chain payments are broadcast by callers; payment starts only after confirmed Commit."),
        ))
    }

    private fun toolDefinitions(): List<JsonElement> = listOf(
        tool("get_service_catalog", "Get service vault, supported pairs, capacity, and certificates"),
        tool("get_service_status", "Get service synchronization and worker status"),
        tool("get_deal_status", "Get confirmed and pending swap state", mapOf("dealId" to stringSchema()), listOf("dealId")),
        tool("get_deal_certificate", "Get the portable certificate and payment instructions after Commit", mapOf("dealId" to stringSchema()), listOf("dealId")),
        tool("get_service_action", "Get an Ergo protocol outbox action", mapOf("id" to stringSchema()), listOf("id")),
        tool("request_quote", "Request an immutable swap quote", quoteSchemas() + idSchemas(), quoteFields),
        tool("accept_quote", "Accept a quote and start pre-deal attestation", mapOf("quoteId" to stringSchema()) + idSchemas(), listOf("quoteId")),
        tool("submit_payment_proof", "Submit source or destination payment evidence", proofSchemas() + idSchemas(), proofFields),
        tool("request_deal_action", "Request a valid dispute, settlement, refund, or payout transition", actionSchemas() + idSchemas(), listOf("dealId", "action")),
    )

    private fun quoteSchemas() = mapOf(
        "sourceChain" to integerSchema(), "sourceAsset" to stringSchema(), "sourceAddress" to stringSchema(), "sourceAmount" to stringSchema(),
        "destinationChain" to integerSchema(), "destinationAsset" to stringSchema(), "receivingAddress" to stringSchema(), "backupRecipientHash" to stringSchema(),
        "backupRecipientTree" to stringSchema(),
    )
    private fun proofSchemas() = mapOf(
        "dealId" to stringSchema(), "reportKind" to integerSchema(), "address" to stringSchema(), "transactionId" to stringSchema(),
        "eventIndex" to integerSchema(), "proof" to stringSchema(),
    )
    private fun actionSchemas() = mapOf(
        "dealId" to stringSchema(), "action" to stringSchema(), "reportKind" to integerSchema(), "paidDigest" to stringSchema(),
    )
    private fun idSchemas() = mapOf("requestId" to stringSchema(), "traceId" to stringSchema(), "sender" to stringSchema())

    private fun tool(name: String, description: String, properties: Map<String, JsonObject> = emptyMap(), required: List<String> = emptyList()) = JsonObject(mapOf(
        "name" to JsonPrimitive(name), "description" to JsonPrimitive(description),
        "inputSchema" to JsonObject(mapOf(
            "type" to JsonPrimitive("object"), "properties" to JsonObject(properties),
            "required" to JsonArray(required.map(::JsonPrimitive)), "additionalProperties" to JsonPrimitive(false),
        )),
    ))

    private fun randomId() = Blake2b256.digest(ByteArray(32).also(random::nextBytes)).toHex()
    private fun JsonObject.requiredString(name: String) = this[name]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("$name is required")
    private fun JsonObject.optionalId(name: String) = this[name]?.jsonPrimitive?.contentOrNull?.also {
        require(it.length == 64 && runCatching { it.hexToBytes() }.isSuccess) { "$name must be 32-byte hex" }
    }
    private inline fun <reified T> JsonObject.body(): T = json.decodeFromJsonElement(JsonObject(this - setOf("requestId", "traceId", "sender")))
    private fun stringSchema() = JsonObject(mapOf("type" to JsonPrimitive("string")))
    private fun integerSchema() = JsonObject(mapOf("type" to JsonPrimitive("integer"), "format" to JsonPrimitive("int64")))

    companion object {
        private val json = Json { encodeDefaults = true }
        private val supportedVersions = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        private val writeTools = setOf("request_quote", "accept_quote", "submit_payment_proof", "request_deal_action")
        private val quoteFields = listOf("sourceChain", "sourceAsset", "sourceAddress", "sourceAmount", "destinationChain", "destinationAsset", "receivingAddress", "backupRecipientHash", "backupRecipientTree")
        private val proofFields = listOf("dealId", "reportKind", "address", "transactionId")

        private fun error(id: JsonElement?, code: Int, message: String) = JsonObject(mapOf(
            "jsonrpc" to JsonPrimitive("2.0"), "id" to (id ?: JsonNull),
            "error" to JsonObject(mapOf("code" to JsonPrimitive(code), "message" to JsonPrimitive(message))),
        ))

        private fun publicMessage(error: Throwable) = (error.message ?: "rejected")
            .replace(Regex("\\b[0-9a-fA-F]{64}\\b"), "<redacted>")
            .replace(Regex("\\b[1-9A-HJ-NP-Za-km-z]{40,110}\\b"), "<redacted>").take(160)

        private fun tokenMatches(actual: String?, expected: String): Boolean =
            MessageDigest.isEqual(actual.orEmpty().encodeToByteArray(), "Bearer $expected".encodeToByteArray())
    }
}

fun Application.serviceMcpApi(server: ServiceMcpServer) {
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
