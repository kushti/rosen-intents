package p2pgate.rosen.trace

import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.util.Properties
import p2pgate.rosen.offchain.TraceMode

fun main() {
    val mode = TraceMode.valueOf(System.getenv("TRACE_MODE") ?: "METADATA")
    val production = System.getenv("TRACE_PRODUCTION")?.equals("true", ignoreCase = true) == true
    require(!(production && mode == TraceMode.FULL)) { "trace=full is forbidden in production" }
    val jdbcUrl = System.getenv("TRACE_JDBC_URL") ?: "jdbc:postgresql://127.0.0.1:5432/rosen_trace"
    val token = System.getenv("TRACE_TOKEN") ?: error("TRACE_TOKEN is required")
    val properties = Properties().apply {
        System.getenv("TRACE_DB_USER")?.let { setProperty("user", it) }
        System.getenv("TRACE_DB_PASSWORD")?.let { setProperty("password", it) }
    }
    val store = PostgresTraceStore(jdbcUrl, properties)
    val port = System.getenv("TRACE_PORT")?.toIntOrNull() ?: 9090
    embeddedServer(Netty, host = "127.0.0.1", port = port) { traceApi(store, token) }.start(wait = true)
}
