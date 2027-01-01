package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.int
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.LongsValue
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.TrackedVault
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.verifySignature

class ServiceApiTest {
    private val readToken = "r".repeat(32)
    private val writeToken = "w".repeat(32)

    @Test
    fun `HTTPS quotes and terms signing are authenticated idempotent and canonical`() = testApplication {
        val store = InMemoryServiceStore()
        val service = serviceApplication(store)
        val handler = ServiceRequestHandler(service, store, serviceOwner, clockSeconds = { 100 })
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val runtime = ServiceRuntimeState(2).apply { chainHeight = 100; nodeHeight = 100; relaysUp = 2 }
        application { serviceHttpApi(service, handler, runtime, readToken, writeToken, metrics) }
        val client = createClient { install(ContentNegotiation) { json(Json { encodeDefaults = true }) } }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/service/catalog").status)
        assertEquals(HttpStatusCode.OK, client.get("/v1/service/catalog") { header("Authorization", "Bearer $readToken") }.status)
        assertEquals(HttpStatusCode.OK, client.get("/health/live").status)
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/health/ready").status)
        repeat(8) { index ->
            store.upsertOperatorCatalog(OperatorCatalogRecord(serviceSourcePool, index, p2pgate.rosen.offchain.nostr.RosenCatalog(
                "04".repeat(32), serviceSourcePool, "13".repeat(32), "14".repeat(65), "1000",
                listOf("wss://one", "wss://two"), operatorIndex = index,
            )))
        }
        runtime.connectorHealth = mapOf("monero" to mapOf("moneroDaemon" to true))
        assertEquals(HttpStatusCode.OK, client.get("/health/ready").status)

        val quote = envelope(MessageTypes.QUOTE_REQUEST, serviceQuoteRequest(), "10")
        val first = client.postEnvelope("/v1/service/quotes", quote)
        val replay = client.postEnvelope("/v1/service/quotes", quote)
        assertEquals(first, replay)
        val quoteResponse = Json.decodeFromString(ProtocolEnvelope.serializer(), first)
        assertTrue(quoteResponse.verifySignature(RosenSchnorr.publicKey(serviceOwner)))
        val option = Json.decodeFromJsonElement(QuoteResponseBody.serializer(), quoteResponse.body).quotes.single()
        assertEquals("950000", option.minimumReceiveAmount)

        val conflicting = envelope(MessageTypes.QUOTE_REQUEST, serviceQuoteRequest().copy(sourceAmount = "1000001"), "10")
        assertEquals(HttpStatusCode.Conflict, client.postEnvelopeStatus("/v1/service/quotes", conflicting))

        val signed = client.postEnvelope("/v1/service/deals/sign", envelope(MessageTypes.DEAL_PROPOSAL, AcceptQuoteBody(option.quoteId), "12"))
        val termsResponse = Json.decodeFromJsonElement(
            TermsSignatureResponseBody.serializer(), Json.decodeFromString(ProtocolEnvelope.serializer(), signed).body,
        )
        val terms = RosenDealTerms.decode(termsResponse.encodedTerms.hexToBytes(), 1_000_000, 10_000)
        assertEquals(1, terms.nonce)
        assertEquals(1_000_000, terms.sourceAmount)
        assertEquals(950_000, terms.minimumReceiveAmount)
        assertEquals(1, store.listDeals().size)
        val retried = client.postEnvelope("/v1/service/deals/sign", envelope(MessageTypes.DEAL_PROPOSAL, AcceptQuoteBody(option.quoteId), "13"))
        assertTrue(retried.contains(termsResponse.encodedTerms))
        assertEquals(1, store.listDeals().size)
    }

    @Test
    fun `MCP enforces write scope and returns structured quotes`() = testApplication {
        val store = InMemoryServiceStore()
        val service = serviceApplication(store)
        val handler = ServiceRequestHandler(service, store, serviceOwner, clockSeconds = { 100 })
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val server = ServiceMcpServer(service, handler, readToken, writeToken, metrics, clockSeconds = { 100 })
        application { serviceMcpApi(server) }
        val initialized = mcp("""{"jsonrpc":"2.0","id":0,"method":"initialize"}""")
        assertEquals("rosen-swap-service", initialized["result"]?.jsonObject?.get("serverInfo")?.jsonObject?.get("name")?.jsonPrimitive?.content)
        val tools = mcp("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        val names = tools["result"]?.jsonObject?.get("tools")?.jsonArray?.map { it.jsonObject.getValue("name").jsonPrimitive.content }.orEmpty()
        assertTrue("request_quote" in names)
        val request = JsonObject(mapOf(
            "jsonrpc" to JsonPrimitive("2.0"), "id" to JsonPrimitive(2), "method" to JsonPrimitive("tools/call"),
            "params" to JsonObject(mapOf(
                "name" to JsonPrimitive("request_quote"),
                "arguments" to JsonObject(Json.encodeToJsonElement(serviceQuoteRequest()).jsonObject + mapOf(
                    "requestId" to JsonPrimitive("10".repeat(32)), "traceId" to JsonPrimitive("11".repeat(32)),
                )),
            )),
        ))
        val denied = mcp(request.toString())
        assertEquals(-32001, denied["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int)
        val accepted = mcp(request.toString(), writeToken)
        val quotes = accepted["result"]?.jsonObject?.get("structuredContent")?.jsonObject?.get("quotes")?.jsonArray
        assertEquals(1, quotes?.size)
        assertEquals(1, store.request("mcp-write", "mcp-agent", "10".repeat(32))?.let { 1 })
    }

    @Test
    fun `an action request is answered with the action it started`() = runTest {
        val store = InMemoryServiceStore()
        val started = { dealId: String ->
            ServiceActionRecord(
                "e0".repeat(32), dealId, ServiceActionType.OPEN_DISPUTE, 1, state = ServiceOutboxState.BROADCAST,
                transaction = ChainTransaction("tx", 100, emptyList(), emptyList(), emptyList()),
                requestHash = "", stateVersion = 100, createdAt = 1, updatedAt = 1,
            )
        }
        val orchestrator = object : ServiceOrchestrator by FakeServiceOrchestrator() {
            override suspend fun requestAction(deal: DealRecord, request: DealActionBody) = started(deal.dealId)
        }
        val service = serviceApplication(store, orchestrator = orchestrator)
        val option = service.quote("bot", "11".repeat(32), serviceQuoteRequest()).quotes.single()
        val dealId = service.acceptQuote("bot", AcceptQuoteBody(option.quoteId)).dealId
        val handler = ServiceRequestHandler(service, store, serviceOwner, clockSeconds = { 100 })
        val answer = handler.handle("bot", "actions", envelope("ServiceActionRequest", ServiceActionRequestBody(dealId, "OPEN_DISPUTE", 1), "15"))
        assertEquals(started(dealId).response(), Json.decodeFromJsonElement(ServiceActionResponse.serializer(), answer.body))
    }

    @Test
    fun `acceptance permanently binds the current vault nonce`() = runTest {
        val store = InMemoryServiceStore()
        val service = serviceApplication(store)
        val first = service.quote("bot", "11".repeat(32), serviceQuoteRequest()).quotes.single()
        val second = service.quote("bot", "12".repeat(32), serviceQuoteRequest().copy(sourceAmount = "1000001")).quotes.single()
        val accepted = service.acceptQuote("bot", AcceptQuoteBody(first.quoteId))
        val retry = service.acceptQuote("bot", AcceptQuoteBody(first.quoteId))
        assertEquals(accepted.encodedTerms, retry.encodedTerms)
        assertFailsWith<IllegalStateException> { service.acceptQuote("bot", AcceptQuoteBody(second.quoteId)) }
        assertEquals(accepted.dealId, store.nonceDeal(serviceVault, 1))
    }

    @Test
    fun `quotes cover configured vaults and acceptance uses the selected vault`() = runTest {
        val indexer = serviceTestIndexer()
        serviceAddVault(indexer)
        val store = InMemoryServiceStore()
        val service = serviceApplication(store, indexer, vaultIds = listOf(serviceVault, serviceSecondVault))
        val catalog = service.catalog()
        assertEquals(listOf(serviceVault, serviceSecondVault), catalog.vaults.map { it.vaultId })
        assertTrue(catalog.vaults.all { it.operating && it.certificate.isNotBlank() })

        val options = service.quote("bot", "11".repeat(32), serviceQuoteRequest()).quotes
        assertEquals(2, options.size)
        assertEquals(setOf(serviceVault, serviceSecondVault), options.map { it.vaultId }.toSet())
        assertEquals(2, options.map { it.quoteId }.toSet().size)
        assertTrue(options.all { it.collateralAssetId == "aa".repeat(32) })

        val second = options.single { it.vaultId == serviceSecondVault }
        val first = options.single { it.vaultId == serviceVault }
        val acceptedSecond = service.acceptQuote("bot", AcceptQuoteBody(second.quoteId))
        val acceptedFirst = service.acceptQuote("bot", AcceptQuoteBody(first.quoteId))
        val secondTerms = RosenDealTerms.decode(acceptedSecond.encodedTerms.hexToBytes(), 1_000_000, 10_000)
        val firstTerms = RosenDealTerms.decode(acceptedFirst.encodedTerms.hexToBytes(), 1_000_000, 10_000)
        assertEquals(serviceSecondVault, secondTerms.vaultId.toHex())
        assertEquals(serviceVault, firstTerms.vaultId.toHex())
        assertEquals(1, secondTerms.nonce)
        assertEquals(1, firstTerms.nonce)
        assertFalse(secondTerms.sourceAddress.contentEquals(firstTerms.sourceAddress))
        assertFalse(secondTerms.serviceDepositAddress.contentEquals(firstTerms.serviceDepositAddress))
        assertFalse(secondTerms.receivingAddress.contentEquals(firstTerms.receivingAddress))
        assertEquals(second.quoteId, store.deal(acceptedSecond.dealId)?.quoteId)
        assertEquals(first.quoteId, store.deal(acceptedFirst.dealId)?.quoteId)
        assertEquals(acceptedSecond.dealId, store.nonceDeal(serviceSecondVault, 1))
        assertEquals(acceptedFirst.dealId, store.nonceDeal(serviceVault, 1))
        assertEquals(2, store.listDeals().size)
        assertEquals(2, service.status().vaultCount)
    }

    @Test
    fun `unavailable vault is excluded without blocking other vaults`() = runTest {
        val indexer = serviceTestIndexer()
        serviceAddVault(indexer)
        val unavailable = indexer.vaults.getValue(serviceVault).box
        indexer.vaults[serviceVault] = TrackedVault(unavailable.copy(
            registers = unavailable.registers + (8 to LongsValue(listOf(0, 1))),
        ))
        val store = InMemoryServiceStore()
        val service = serviceApplication(store, indexer, vaultIds = listOf(serviceVault, serviceSecondVault))

        val catalog = service.catalog().vaults.associateBy { it.vaultId }
        assertFalse(catalog.getValue(serviceVault).operating)
        assertTrue(catalog.getValue(serviceSecondVault).operating)

        val option = service.quote("bot", "11".repeat(32), serviceQuoteRequest()).quotes.single()
        assertEquals(serviceSecondVault, option.vaultId)
        val accepted = service.acceptQuote("bot", AcceptQuoteBody(option.quoteId))
        val terms = RosenDealTerms.decode(accepted.encodedTerms.hexToBytes(), 1_000_000, 10_000)
        assertEquals(serviceSecondVault, terms.vaultId.toHex())
        assertEquals(accepted.dealId, store.nonceDeal(serviceSecondVault, 1))
        assertNull(store.nonceDeal(serviceVault, 1))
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

    private suspend fun HttpClient.postEnvelope(path: String, envelope: ProtocolEnvelope): String {
        val response = post(path) {
            header("Authorization", "Bearer $writeToken")
            contentType(ContentType.Application.Json)
            setBody(envelope)
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.bodyAsText()
    }

    private suspend fun HttpClient.postEnvelopeStatus(path: String, envelope: ProtocolEnvelope) = post(path) {
        header("Authorization", "Bearer $writeToken")
        contentType(ContentType.Application.Json)
        setBody(envelope)
    }.status

    private inline fun <reified T> envelope(type: String, body: T, requestIdByte: String) = ProtocolEnvelope.create(
        "04".repeat(32), "11".repeat(32), requestIdByte.repeat(32), type,
        Json.encodeToJsonElement(body).jsonObject, "test-bot", 100, 1000,
    )
}
