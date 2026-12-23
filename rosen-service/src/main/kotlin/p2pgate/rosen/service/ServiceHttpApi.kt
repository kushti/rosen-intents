package p2pgate.rosen.service

import java.security.MessageDigest
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.ProtocolEnvelope

fun Application.serviceHttpApi(
    application: RosenServiceApplication,
    handler: ServiceRequestHandler,
    runtime: ServiceRuntimeState,
    readToken: String,
    writeToken: String,
    metrics: PrometheusMeterRegistry,
) {
    if (pluginOrNull(ContentNegotiation) == null) install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    install(StatusPages) {
        exception<ServiceRequestConflict> { call, cause -> call.respond(HttpStatusCode.Conflict, errorBody(cause.message)) }
        exception<IllegalStateException> { call, cause -> call.respond(HttpStatusCode.Conflict, errorBody(cause.message)) }
        exception<IllegalArgumentException> { call, cause -> call.respond(HttpStatusCode.BadRequest, errorBody(cause.message)) }
        exception<Throwable> { call, _ -> call.respond(HttpStatusCode.InternalServerError, errorBody("internal_error")) }
    }
    routing {
        get("/health/live") { call.respond(mapOf("status" to "ok")) }
        get("/health/ready") {
            val status = application.status()
            val reasons = mutableListOf<String>()
            if (!status.databaseUp) reasons += "database_unavailable"
            if (status.chainHeight < 0) reasons += "chain_not_synchronized"
            if (status.nodeHeight - status.chainHeight > 2) reasons += "chain_sync_lag"
            if (status.relaysUp < status.relaysRequired) reasons += "nostr_relays_unavailable"
            if (status.operatorCatalogs < runtime.requiredOperatorCatalogs) reasons += "operator_catalogs_incomplete"
            if (runtime.connectorHealth.isEmpty()) reasons += "evidence_connectors_unavailable"
            runtime.connectorHealth.forEach { (chain, components) ->
                components.forEach { (component, up) -> if (!up) reasons += "${chain}_${component}_unavailable" }
            }
            val ready = reasons.isEmpty()
            val body = ServiceReadyResponse(ready, reasons)
            if (ready) call.respond(body) else call.respond(HttpStatusCode.ServiceUnavailable, body)
        }
        get("/metrics") { call.respondText(metrics.scrape(), ContentType.Text.Plain) }
        get("/v1/service/catalog") {
            if (!call.authorized(readToken)) return@get call.unauthorized()
            call.respond(application.catalog())
        }
        get("/v1/service/status") {
            if (!call.authorized(readToken)) return@get call.unauthorized()
            call.respond(application.status())
        }
        get("/v1/service/deals/{dealId}") {
            if (!call.authorized(readToken)) return@get call.unauthorized()
            call.respond(application.dealStatus(call.parameters["dealId"].orEmpty()))
        }
        get("/v1/service/deals/{dealId}/certificate") {
            if (!call.authorized(readToken)) return@get call.unauthorized()
            call.respond(application.certificate(call.parameters["dealId"].orEmpty()))
        }
        get("/v1/service/actions/{id}") {
            if (!call.authorized(readToken)) return@get call.unauthorized()
            call.respond(application.action(call.parameters["id"].orEmpty()))
        }
        suspend fun envelope(call: ApplicationCall, operation: String) {
            if (!call.authorized(writeToken)) return call.unauthorized()
            val contentLength = call.request.headers["Content-Length"]?.toLongOrNull()
            if (contentLength != null && contentLength > MAX_ENVELOPE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, errorBody("payload_too_large"))
                return
            }
            val text = call.receiveText()
            if (text.encodeToByteArray().size > MAX_ENVELOPE_BYTES) {
                call.respond(HttpStatusCode.PayloadTooLarge, errorBody("payload_too_large"))
                return
            }
            val incoming = Json.decodeFromString(ProtocolEnvelope.serializer(), text)
            call.respond(handler.handle("https-write", operation, incoming, call.parameters["dealId"]))
        }
        post("/v1/service/quotes") { envelope(call, "quotes") }
        post("/v1/service/deals/sign") { envelope(call, "sign") }
        post("/v1/service/proofs") { envelope(call, "proofs") }
        post("/v1/service/status") { envelope(call, "status") }
        post("/v1/service/deals/{dealId}/actions") { envelope(call, "actions") }
    }
}

private const val MAX_ENVELOPE_BYTES = 1_048_576

private fun ApplicationCall.authorized(expected: String): Boolean {
    val actual = request.headers["Authorization"]?.encodeToByteArray() ?: return false
    return MessageDigest.isEqual(actual, "Bearer $expected".encodeToByteArray())
}

private suspend fun ApplicationCall.unauthorized() = respond(HttpStatusCode.Unauthorized, errorBody("unauthorized"))
private fun errorBody(message: String?) = mapOf("error" to (message?.let {
    it.replace(Regex("\\b[0-9a-fA-F]{64}\\b"), "<redacted>")
        .replace(Regex("\\b[1-9A-HJ-NP-Za-km-z]{40,110}\\b"), "<redacted>").take(160)
} ?: "bad_request"))
