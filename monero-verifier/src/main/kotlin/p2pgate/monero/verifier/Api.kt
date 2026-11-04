package p2pgate.monero.verifier

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The verifier API (`phase-1-monero-oracle.md` §4.6). Redaction (§4.7): no
 * response carries the full address, a proof, or a txid — the request DTOs
 * accept them, the store keeps them, and nothing else sees them.
 */

@Serializable
data class WatchRequest(
    val dealTermsV2: String,
    val address: String,
    val amountPiconero: String,
    val expiresAt: Long,
    val minConfirmations: Int? = null,
)

@Serializable
data class WatchResponse(val dealId: String)

@Serializable
data class AttestationRequest(val dealId: String, val txid: String, val proof: String)

@Serializable
data class AttestationPostedResponse(val dealId: String, val boxId: String)

@Serializable
data class AttestationPendingResponse(val dealId: String, val confirmations: Long, val required: Int)

@Serializable
data class AttestationStatusResponse(val dealId: String, val status: String, val boxId: String? = null)

@Serializable
data class ErrorResponse(
    val reason: String,
    val field: String? = null,
    val confirmations: Long? = null,
    val required: Int? = null,
)

@Serializable
data class HealthResponse(
    val moneroLag: Long,
    val walletRpcOk: Boolean,
    val lastAttestationAge: Long?,
    val pendingCount: Int,
)

/** The health probe behind `GET /v1/health`. */
class HealthProbe(
    private val daemon: MoneroDaemonRpc,
    private val wallet: MoneroWalletRpc,
    private val store: WatchStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun health(): HealthResponse {
        val lag = runCatching { daemon.getInfo().let { (it.targetHeight - it.height).coerceAtLeast(0) } }.getOrDefault(-1)
        val walletOk = runCatching { wallet.getHeight() }.isSuccess
        val lastAge = store.lastPostedAt()?.let { (clock() - it) / 1000 }
        val pending = store.byStatus(WatchStatus.CONFIRMING, WatchStatus.READY).size
        return HealthResponse(lag, walletOk, lastAge, pending)
    }
}

fun Application.verifierApi(
    pipeline: Pipeline,
    store: WatchStore,
    config: Config,
    healthProbe: HealthProbe,
) {
    install(ContentNegotiation) {
        json(Json { encodeDefaults = true; ignoreUnknownKeys = true })
    }
    install(StatusPages) {
        exception<Throwable> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(reason = "bad_request"))
        }
    }

    fun ApplicationCall.bearerOk(): Boolean =
        request.headers["Authorization"] == "Bearer ${config.watchToken}"

    routing {
        post("/internal/watch") {
            if (!call.bearerOk()) {
                call.respond(HttpStatusCode.Unauthorized, ErrorResponse(reason = "unauthorized"))
                return@post
            }
            val req = runCatching { call.receive<WatchRequest>() }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse(reason = "bad_request"))
            when (val result = pipeline.register(
                req.dealTermsV2, req.address, req.amountPiconero, req.expiresAt, req.minConfirmations,
            )) {
                is Pipeline.RegisterResult.Registered ->
                    call.respond(HttpStatusCode.OK, WatchResponse(result.dealId))
                is Pipeline.RegisterResult.Conflict ->
                    call.respond(HttpStatusCode.Conflict, ErrorResponse(reason = "conflict", field = "dealId"))
                is Pipeline.RegisterResult.Invalid ->
                    call.respond(HttpStatusCode.UnprocessableEntity, ErrorResponse(reason = "invalid", field = result.field))
            }
        }

        post("/v1/attestations") {
            val req = runCatching { call.receive<AttestationRequest>() }.getOrNull()
                ?: return@post call.respond(HttpStatusCode.BadRequest, ErrorResponse(reason = "bad_request"))
            when (val outcome = pipeline.attest(req.dealId, req.txid, req.proof)) {
                is Pipeline.AttestOutcome.Posted ->
                    call.respond(HttpStatusCode.OK, AttestationPostedResponse(outcome.dealId, outcome.boxId))
                is Pipeline.AttestOutcome.Pending ->
                    call.respond(
                        HttpStatusCode.Accepted,
                        AttestationPendingResponse(outcome.dealId, outcome.confirmations, outcome.required),
                    )
                is Pipeline.AttestOutcome.Rejected ->
                    call.respond(
                        HttpStatusCode.fromValue(outcome.httpStatus),
                        ErrorResponse(outcome.reason, confirmations = outcome.confirmations, required = outcome.required),
                    )
            }
        }

        get("/v1/attestations/{id}") {
            val id = call.parameters["id"] ?: ""
            val entry = store.find(id)
            if (entry == null) {
                call.respond(HttpStatusCode.NotFound, ErrorResponse(reason = "unknown_deal"))
            } else {
                call.respond(AttestationStatusResponse(entry.dealId, entry.status.name, entry.attestationBoxId))
            }
        }

        get("/v1/health") {
            call.respond(healthProbe.health())
        }
    }
}
