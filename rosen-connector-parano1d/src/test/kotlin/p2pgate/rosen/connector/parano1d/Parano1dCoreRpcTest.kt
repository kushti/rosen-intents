package p2pgate.rosen.connector.parano1d

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.JsonRpcException
import p2pgate.rosen.offchain.toHex

class Parano1dCoreRpcTest {
    @Test
    fun `HTTP adapter parses address receipt chain and wallet responses with bearer authorization`() = runTest {
        var authorization: String? = null
        val owner = "11".repeat(32)
        val txid = "ab".repeat(32)
        val client = HttpClient(MockEngine { request ->
            authorization = request.headers["Authorization"]
            val body = (request.body as io.ktor.http.content.TextContent).text
            val result = when {
                "\"method\":\"paranoid_validateAddress\"" in body -> """{"valid":true,"bech32":"o1recipient","hex":"$owner"}"""
                "\"method\":\"paranoid_verifyReceipt\"" in body -> """{"merkle_valid":true,"canonical":true,"confirmed":true,"authenticated_summary":{"txid":"$txid","claimed_height":100,"outputs":[{"owner":"o1recipient","amount_micronoid":100000}]}}"""
                "\"method\":\"paranoid_getBlockHeader\"" in body -> """{"height":100,"hash":"block-100"}"""
                "\"method\":\"paranoid_getChainInfo\"" in body -> """{"height":117}"""
                "\"method\":\"paranoid_walletNextAddress\"" in body -> """{"address":"o1fresh","key_index":2}"""
                else -> error("unexpected request $body")
            }
            respond("{\"result\":$result}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val rpc = Parano1dCoreRpc("http://parano1d", client, "Bearer test-token")
        val address = rpc.validateAddress("o1recipient")!!
        assertEquals("o1recipient", address.canonical)
        assertEquals(owner, address.owner.toHex())
        val receipt = rpc.verifyReceipt("aabb")
        assertTrue(receipt.merkleValid && receipt.canonical && receipt.confirmed)
        assertEquals(txid, receipt.summary?.transactionId)
        assertEquals(100_000uL, receipt.summary?.outputs?.single()?.amountMicroNoid)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(117L, rpc.headHeight())
        assertEquals("o1fresh", rpc.nextAddress())
        assertEquals("Bearer test-token", authorization)
    }

    @Test
    fun `malformed address returns null and receipt RPC errors propagate`() = runTest {
        val addressClient = HttpClient(MockEngine {
            respond(
                """{"result":{"valid":true,"bech32":"o1recipient"}}""",
                headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())),
            )
        })
        assertNull(Parano1dCoreRpc("http://parano1d", addressClient).validateAddress("o1recipient"))

        val receiptClient = HttpClient(MockEngine {
            respond("""{"error":{"code":-32000,"message":"malformed receipt"}}""")
        })
        assertFailsWith<JsonRpcException> {
            Parano1dCoreRpc("http://parano1d", receiptClient).verifyReceipt("aabb")
        }
    }
}
