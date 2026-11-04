package p2pgate.monero.verifier

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The §4.6 endpoints over Ktor's test host, plus §7.2.6: the redaction rule —
 * a full happy-path run must leave neither the address nor the proof nor the
 * txid in the captured logs or any `/v1/` response body.
 */
class ApiSpec {

    private val json = Json { ignoreUnknownKeys = true }
    private val txid = "9e".repeat(32)
    private val proof = "InV2REDACTIONMARKERproof"
    private val address = TestSupport.MAINNET_1

    private fun watchBody(terms: p2pgate.monero.DealTermsV2, addr: String = address): String =
        """{"dealTermsV2":"${terms.encode().toHex()}","address":"$addr",""" +
            """"amountPiconero":"${terms.amount}","expiresAt":${TestSupport.QUOTE_EXPIRY},"minConfirmations":10}"""

    private fun attestBody(dealId: String): String =
        """{"dealId":"$dealId","txid":"$txid","proof":"$proof"}"""

    private fun PipelineHarness.readyDaemon(inclusionHeight: Long = 1_990) {
        daemon.txs[txid] = DaemonTx(txid, inclusionHeight, inPool = false)
        daemon.headers[inclusionHeight] = DaemonBlockHeader(inclusionHeight, "ef".repeat(32))
    }

    @Test
    fun `watch requires the bearer token`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        val terms = TestSupport.makeTerms(address)

        val anon = client.post("/internal/watch") {
            contentType(ContentType.Application.Json)
            setBody(watchBody(terms))
        }
        assertEquals(HttpStatusCode.Unauthorized, anon.status)

        val authed = client.post("/internal/watch") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer test-watch-token")
            setBody(watchBody(terms))
        }
        assertEquals(HttpStatusCode.OK, authed.status)
        val body = json.parseToJsonElement(authed.bodyAsText()).jsonObject
        assertEquals(terms.dealId.toHex(), body["dealId"]!!.jsonPrimitive.content)
    }

    @Test
    fun `watch with a mismatched recipientHash is 422 naming the field`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        val terms = TestSupport.makeTerms(address)
        val response = client.post("/internal/watch") {
            contentType(ContentType.Application.Json)
            header("Authorization", "Bearer test-watch-token")
            setBody(watchBody(terms, addr = TestSupport.MAINNET_2))
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("recipientHash", body["field"]!!.jsonPrimitive.content)
    }

    @Test
    fun `happy path posts and reports status, unknown ids are 404`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        h.readyDaemon()
        val dealId = h.registerValid()

        val posted = client.post("/v1/attestations") {
            contentType(ContentType.Application.Json)
            setBody(attestBody(dealId))
        }
        assertEquals(HttpStatusCode.OK, posted.status)
        val postedBody = json.parseToJsonElement(posted.bodyAsText()).jsonObject
        assertEquals(dealId, postedBody["dealId"]!!.jsonPrimitive.content)
        assertTrue(postedBody["boxId"]!!.jsonPrimitive.content.isNotBlank())

        val status = client.get("/v1/attestations/$dealId")
        assertEquals(HttpStatusCode.OK, status.status)
        val statusBody = json.parseToJsonElement(status.bodyAsText()).jsonObject
        assertEquals("POSTED", statusBody["status"]!!.jsonPrimitive.content)

        assertEquals(HttpStatusCode.NotFound, client.get("/v1/attestations/${"00".repeat(32)}").status)
    }

    @Test
    fun `a pending attestation is 202 with confirmations and required`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        h.readyDaemon(inclusionHeight = 1_995) // 5 confirmations
        val dealId = h.registerValid()

        val response = client.post("/v1/attestations") {
            contentType(ContentType.Application.Json)
            setBody(attestBody(dealId))
        }
        assertEquals(HttpStatusCode.Accepted, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(5L, body["confirmations"]!!.jsonPrimitive.long)
        assertEquals(10L, body["required"]!!.jsonPrimitive.long)
    }

    @Test
    fun `a second deal while one is in flight is 409 in_flight`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        h.readyDaemon()
        val deal1 = h.registerValid(address = TestSupport.MAINNET_1, nonce = ByteArray(16) { it.toByte() })
        val deal2 = h.registerValid(address = TestSupport.MAINNET_2, nonce = ByteArray(16) { (it + 1).toByte() })
        h.daemon.txs["7d".repeat(32)] = DaemonTx("7d".repeat(32), 1_990, inPool = false)

        assertEquals(
            HttpStatusCode.OK,
            client.post("/v1/attestations") {
                contentType(ContentType.Application.Json)
                setBody(attestBody(deal1))
            }.status,
        )
        val second = client.post("/v1/attestations") {
            contentType(ContentType.Application.Json)
            setBody("""{"dealId":"$deal2","txid":"${"7d".repeat(32)}","proof":"$proof"}""")
        }
        assertEquals(HttpStatusCode.Conflict, second.status)
        val body = json.parseToJsonElement(second.bodyAsText()).jsonObject
        assertEquals("in_flight", body["reason"]!!.jsonPrimitive.content)
    }

    @Test
    fun `health reports lag, wallet liveness and pending count`() = testApplication {
        val h = PipelineHarness()
        h.daemon.targetHeight = 2_007
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }

        val response = client.get("/v1/health")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals(7L, body["moneroLag"]!!.jsonPrimitive.long)
        assertEquals(true, body["walletRpcOk"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(0L, body["pendingCount"]!!.jsonPrimitive.long)
    }

    @Test
    fun `7_2_6 redaction — logs and v1 responses never carry the address, proof or txid`() = testApplication {
        val h = PipelineHarness()
        application { verifierApi(h.pipeline, h.store, h.config, HealthProbe(h.daemon, h.wallet, h.store)) }
        h.readyDaemon()
        val dealId = h.registerValid()

        val responses = mutableListOf<String>()
        responses += client.post("/v1/attestations") {
            contentType(ContentType.Application.Json)
            setBody(attestBody(dealId))
        }.let { it.status.also { s -> assertEquals(HttpStatusCode.OK, s) }; it.bodyAsText() }
        responses += client.get("/v1/attestations/$dealId").bodyAsText()
        responses += client.get("/v1/health").bodyAsText()

        // A rejected attestation too — error payloads are part of the surface.
        responses += client.post("/v1/attestations") {
            contentType(ContentType.Application.Json)
            setBody(attestBody("00".repeat(32)))
        }.bodyAsText()

        for (line in h.log.lines + responses) {
            assertFalse(line.contains(address), "address leaked into: $line")
            assertFalse(line.contains(proof), "proof leaked into: $line")
            assertFalse(line.contains(txid), "txid leaked into: $line")
        }
        assertTrue(h.log.lines.isNotEmpty(), "the happy path must have logged something")
    }
}
