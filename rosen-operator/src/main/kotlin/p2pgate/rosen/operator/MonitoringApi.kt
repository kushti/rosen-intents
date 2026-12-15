package p2pgate.rosen.operator

import java.security.MessageDigest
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
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.serialization.json.Json

fun Application.operatorMonitoringApi(query: OperatorQueryService, readToken: String, metrics: PrometheusMeterRegistry) {
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    install(StatusPages) {
        exception<Throwable> { call, _ ->
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "bad_request"))
        }
    }
    routing {
        get("/health/live") { call.respond(mapOf("status" to "ok")) }
        get("/health/ready") {
            val readiness = query.ready()
            if (readiness.ready) call.respond(readiness) else call.respond(HttpStatusCode.ServiceUnavailable, readiness)
        }
        get("/metrics") { call.respondText(metrics.scrape(), ContentType.Text.Plain) }
        get("/v1/operator/status") {
            if (!call.authorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(query.status())
        }
        get("/v1/operator/actions") {
            if (!call.authorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            call.respond(query.actions(call.pageLimit(), call.pageOffset()))
        }
        get("/v1/operator/actions/{id}") {
            if (!call.authorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val action = query.action(call.parameters["id"].orEmpty())
            if (action == null) call.respond(HttpStatusCode.NotFound) else call.respond(action)
        }
        get("/v1/operator/traces/{traceId}") {
            if (!call.authorized(readToken)) return@get call.respond(HttpStatusCode.Unauthorized)
            val trace = query.trace(call.parameters["traceId"].orEmpty())
            if (trace == null) call.respond(HttpStatusCode.NotFound) else call.respond(trace)
        }
    }
}

internal fun io.ktor.server.application.ApplicationCall.authorized(expected: String): Boolean {
    val actual = request.headers["Authorization"]?.encodeToByteArray() ?: return false
    return MessageDigest.isEqual(actual, "Bearer $expected".encodeToByteArray())
}

internal fun io.ktor.server.application.ApplicationCall.pageLimit(): Int =
    (request.queryParameters["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 100)

internal fun io.ktor.server.application.ApplicationCall.pageOffset(): Int =
    (request.queryParameters["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)
