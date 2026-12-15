package p2pgate.rosen.operator

import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.*
import p2pgate.rosen.offchain.RosenIndexer

class MonitoringAndMcpTest {
    private val readToken = "r".repeat(32)
    private val controlToken = "c".repeat(32)

    @Test
    fun `health status metrics and MCP read tools work with redaction and scopes`() = testApplication {
        val store = InMemoryOperatorStore()
        val runtime = runtime()
        val query = OperatorQueryService(RosenIndexer(operatorTestManifest()), store, runtime, null, null)
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val server = McpServer(query, DisabledMcpControlPlane(), readToken, null, false, metrics)
        application {
            operatorMonitoringApi(query, readToken, metrics)
            mcpApi(server)
        }
        assertEquals(HttpStatusCode.OK, client.get("/health/live").status)
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/operator/status").status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/operator/status") { header("Authorization", "Bearer $readToken") }.status)

        val initialized = mcp("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}""")
        assertEquals("2025-06-18", initialized["result"]?.jsonObject?.get("protocolVersion")?.jsonPrimitive?.content)
        val tools = mcp("""{"jsonrpc":"2.0","id":2,"method":"tools/list"}""")
        val names = tools["result"]?.jsonObject?.get("tools")?.jsonArray?.map { it.jsonObject.getValue("name").jsonPrimitive.content }.orEmpty()
        assertTrue("get_operator_status" in names)
        assertFalse("pause_automation" in names)
        val status = mcp("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_operator_status","arguments":{}}}""")
        assertEquals(runtime.deploymentId, status["result"]?.jsonObject?.get("structuredContent")?.jsonObject?.get("deploymentId")?.jsonPrimitive?.content)
        assertTrue(metrics.scrape().contains("rosen_operator_mcp_requests_total"))
    }

    @Test
    fun `MCP control requires its own token`() = testApplication {
        val store = InMemoryOperatorStore()
        val query = OperatorQueryService(RosenIndexer(operatorTestManifest()), store, runtime(), null, null)
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val control = McpControlPlane { tool, _ -> JsonObject(mapOf("tool" to JsonPrimitive(tool), "ok" to JsonPrimitive(true))) }
        val server = McpServer(query, control, readToken, controlToken, true, metrics)
        application { mcpApi(server) }
        val request = """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"pause_automation","arguments":{}}}"""
        val denied = mcp(request, readToken)
        assertEquals(-32001, denied["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int)
        val accepted = mcp(request, controlToken)
        assertEquals(true, accepted["result"]?.jsonObject?.get("structuredContent")?.jsonObject?.get("ok")?.jsonPrimitive?.boolean)
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.mcp(body: String, token: String = readToken): JsonObject {
        val response = client.post("/mcp") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    private fun runtime() = OperatorRuntimeState(
        "04".repeat(32), "01".repeat(32), 0, setOf(OperatorRole.ATTESTATION), false, 1,
    ).apply {
        chainHeight = 100
        nodeHeight = 100
        ergoNodeUp = true
        relaysUp = 1
    }
}
