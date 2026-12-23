package p2pgate.rosen.offchain

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** Handles one validated protocol envelope for an edge operation. */
fun interface EdgeMessageHandler {
    suspend fun handle(operation: String, envelope: ProtocolEnvelope): ProtocolEnvelope
}

class RequestConflict(message: String) : IllegalStateException(message)

/** Provides serialized, idempotent handling of edge requests keyed by sender and request id. */
class EdgeRequestStore {
    private data class Entry(val bodyHash: String, val response: ProtocolEnvelope)
    private val entries = mutableMapOf<String, Entry>()
    private val mutex = Mutex()

    suspend fun handle(handler: EdgeMessageHandler, operation: String, envelope: ProtocolEnvelope): ProtocolEnvelope = mutex.withLock {
        val key = "${envelope.sender}:${envelope.requestId}"
        val existing = entries[key]
        if (existing != null) {
            if (existing.bodyHash != envelope.bodyHash) throw RequestConflict("request id was reused with a different body")
            return@withLock existing.response
        }
        val response = handler.handle(operation, envelope)
        entries[key] = Entry(envelope.bodyHash, response)
        response
    }
}

fun Application.edgeApi(
    role: String,
    bearerToken: String,
    handler: EdgeMessageHandler,
    requestStore: EdgeRequestStore = EdgeRequestStore(),
    clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    traceSink: TraceSink = NoOpTraceSink,
    traceMode: TraceMode = TraceMode.METADATA,
) {
    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = false }) }
    install(StatusPages) {
        exception<RequestConflict> { call, cause ->
            call.respond(HttpStatusCode.Conflict, mapOf("error" to cause.message))
        }
        exception<Throwable> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to (cause.message ?: "bad_request")))
        }
    }
    routing {
        suspend fun handle(call: io.ktor.server.application.ApplicationCall, operation: String) {
            if (call.request.headers["Authorization"] != "Bearer $bearerToken") {
                call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "unauthorized"))
                return
            }
            val envelope = call.receive<ProtocolEnvelope>()
            val incoming = traceMessage(envelope, envelope.sender, role, TraceTransport.HTTPS, operation, if (traceMode == TraceMode.FULL) CanonicalJson.canonicalText(envelope.body) else null, false)
            traceSink.record(TraceRecord(incoming, traceObservation(incoming, TracePhase.RECEIVE, role, "received", clockSeconds())))
            try {
                envelope.validate(clockSeconds())
                traceSink.record(TraceRecord(incoming, traceObservation(incoming, TracePhase.VALIDATION, role, "validated", clockSeconds())))
                val response = requestStore.handle(handler, operation, envelope)
                traceSink.record(TraceRecord(incoming, traceObservation(incoming, TracePhase.COMPLETE, role, "completed", clockSeconds())))
                val outgoing = traceMessage(response, role, response.sender, TraceTransport.HTTPS, operation, if (traceMode == TraceMode.FULL) CanonicalJson.canonicalText(response.body) else null, false)
                traceSink.record(TraceRecord(outgoing, traceObservation(outgoing, TracePhase.SEND, role, "sent", clockSeconds())))
                call.respond(response)
            } catch (error: Throwable) {
                traceSink.record(TraceRecord(incoming, traceObservation(incoming, TracePhase.ERROR, role, "failed", clockSeconds(), error.message)))
                throw error
            }
        }
        post("/v1/$role/quotes") { handle(call, "quotes") }
        post("/v1/$role/deals/sign") { handle(call, "sign") }
        post("/v1/$role/proofs") { handle(call, "proofs") }
        post("/v1/$role/status") { handle(call, "status") }
    }
}
