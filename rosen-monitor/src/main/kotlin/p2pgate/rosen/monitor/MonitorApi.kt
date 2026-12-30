package p2pgate.rosen.monitor

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.serialization.kotlinx.json.json
import java.security.MessageDigest
import kotlinx.serialization.json.Json

fun Application.monitorApi(application: MonitorApplication, readToken: String, runtimeStaleAfterMs: Long = 30_000) {
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause -> call.respond(HttpStatusCode.BadRequest, mapOf("error" to (cause.message ?: "bad_request"))) }
        exception<Throwable> { call, _ -> call.respond(HttpStatusCode.InternalServerError, mapOf("error" to "internal_error")) }
    }
    routing {
        get("/health/live") { call.respond(mapOf("status" to "ok")) }
        get("/health/ready") {
            val (ready, reasons) = application.ready()
            val body = MonitorReadyResponse(ready, reasons)
            if (ready) call.respond(body) else call.respond(HttpStatusCode.ServiceUnavailable, body)
        }
        get("/metrics") { call.respondText(application.prometheus(staleAfterMs = runtimeStaleAfterMs), ContentType.Text.Plain) }
        get("/") {
            val state = call.request.queryParameters["state"]?.takeIf { it.isNotBlank() }?.let { MonitorDealState.valueOf(it) }
            val deploymentId = call.request.queryParameters["deployment"]?.takeIf { it.isNotBlank() }
            call.respondText(MonitorHtml.index(application, state, call.request.queryParameters["sourceAsset"], deploymentId), ContentType.Text.Html)
        }
        get("/issues") { call.respondText(MonitorHtml.index(application), ContentType.Text.Html) }
        get("/traces") { call.respondText(MonitorHtml.traces(application), ContentType.Text.Html) }
        get("/deals/{deploymentId}/{dealId}") {
            val deploymentId = call.parameters["deploymentId"].orEmpty()
            val details = application.deal(deploymentId, call.parameters["dealId"].orEmpty())
            if (details == null) call.respond(HttpStatusCode.NotFound) else {
                val flows = application.store(deploymentId).traces(details.deal.dealId)
                call.respondText(MonitorHtml.deal(details, flows), ContentType.Text.Html)
            }
        }
        get("/traces/{deploymentId}/{traceId}") {
            val deploymentId = call.parameters["deploymentId"].orEmpty()
            val cached = application.trace(deploymentId, call.parameters["traceId"].orEmpty())
            if (cached == null) call.respond(HttpStatusCode.NotFound) else call.respondText(MonitorHtml.trace(deploymentId, cached), ContentType.Text.Html)
        }

        get("/v1/monitor/overview") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val deployment = call.request.queryParameters["deploymentId"]
            call.respond(if (deployment == null) application.overviews() else listOf(application.store(deployment).overview()))
        }
        get("/v1/monitor/deals") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val filter = MonitorDealFilter(
                state = call.request.queryParameters["state"]?.takeIf { it.isNotBlank() }?.let { MonitorDealState.valueOf(it) },
                serviceId = call.request.queryParameters["serviceId"],
                vaultId = call.request.queryParameters["vaultId"],
                sourceChain = call.request.queryParameters["sourceChain"]?.toIntOrNull(),
                sourceAsset = call.request.queryParameters["sourceAsset"],
                destinationChain = call.request.queryParameters["destinationChain"]?.toIntOrNull(),
                destinationAsset = call.request.queryParameters["destinationAsset"],
                disputed = call.request.queryParameters["disputed"]?.toBooleanStrictOrNull(),
                fromHeight = call.request.queryParameters["fromHeight"]?.toLongOrNull(),
                toHeight = call.request.queryParameters["toHeight"]?.toLongOrNull(),
                fromSignedAt = call.request.queryParameters["fromSignedAt"]?.toLongOrNull(),
                toSignedAt = call.request.queryParameters["toSignedAt"]?.toLongOrNull(),
                limit = (call.request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100),
                cursor = call.request.queryParameters["cursor"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            )
            call.respond(application.deals(call.request.queryParameters["deploymentId"], filter))
        }
        get("/v1/monitor/deals/{dealId}") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val details = application.deal(call.request.queryParameters["deploymentId"].orEmpty(), call.parameters["dealId"].orEmpty())
            if (details == null) call.respond(HttpStatusCode.NotFound) else call.respond(details)
        }
        get("/v1/monitor/traces") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.traces(call.request.queryParameters["deploymentId"].orEmpty(), call.request.queryParameters["dealId"]))
        }
        get("/v1/monitor/traces/{traceId}") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val trace = application.trace(call.request.queryParameters["deploymentId"].orEmpty(), call.parameters["traceId"].orEmpty(), call.request.queryParameters["source"])
            if (trace == null) call.respond(HttpStatusCode.NotFound) else call.respond(trace)
        }
        get("/v1/monitor/services") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.services(call.request.queryParameters["deploymentId"].orEmpty()))
        }
        get("/v1/monitor/vaults") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.store(call.request.queryParameters["deploymentId"].orEmpty()).allVaults())
        }
        get("/v1/monitor/assets") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.store(call.request.queryParameters["deploymentId"].orEmpty()).assetStats())
        }
        get("/v1/monitor/disputes") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.store(call.request.queryParameters["deploymentId"].orEmpty()).allDisputes())
        }
        get("/v1/monitor/pools") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(application.store(call.request.queryParameters["deploymentId"].orEmpty()).allPools())
        }
        get("/v1/monitor/issues") {
            if (!call.monitorAuthorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val active = call.request.queryParameters["active"]?.toBooleanStrictOrNull()
            val issues = application.store(call.request.queryParameters["deploymentId"].orEmpty()).allIssues()
                .filter { active == null || it.active == active }
                .sortedWith(compareByDescending<MonitorIssue> { it.severity.ordinal }.thenByDescending { it.lastHeight })
            call.respond(issues)
        }
    }
}

private fun io.ktor.server.application.ApplicationCall.monitorAuthorized(expected: String): Boolean {
    val actual = request.headers["Authorization"]?.encodeToByteArray() ?: return false
    return MessageDigest.isEqual(actual, "Bearer $expected".encodeToByteArray())
}
