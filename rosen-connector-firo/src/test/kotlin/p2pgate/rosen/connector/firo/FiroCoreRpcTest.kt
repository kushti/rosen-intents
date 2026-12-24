package p2pgate.rosen.connector.firo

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
import p2pgate.rosen.evidence.ChainBlockRef

class FiroCoreRpcTest {
    @Test
    fun `HTTP adapter validates transparent addresses decodes exact outputs and sends authorization`() = runTest {
        var authorization: String? = null
        val client = HttpClient(MockEngine { request ->
            authorization = request.headers["Authorization"]
            val body = (request.body as io.ktor.http.content.TextContent).text
            val result = when {
                "\"method\":\"validateaddress\"" in body -> """{"isvalid":true,"scriptPubKey":"51"}"""
                "\"method\":\"getrawtransaction\"" in body -> """{"txid":"${"ab".repeat(32)}","height":100,"blockhash":"block-100","chainlock":true,"vout":[{"n":0,"value":0.001,"scriptPubKey":{"hex":"51"}},{"n":1,"value":0.00099999,"scriptPubKey":{"hex":"00"}}]}"""
                "\"method\":\"getblockhash\"" in body -> """"block-100""""
                "\"method\":\"getblock\"" in body -> """{"height":100,"hash":"block-100","chainlock":true}"""
                "\"method\":\"getblockchaininfo\"" in body -> """{"blocks":101}"""
                else -> error("unexpected request $body")
            }
            respond("{\"result\":$result}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val rpc = FiroCoreRpc("http://firo", client, "Basic test-credentials")
        assertEquals("51", rpc.validateAddress("address"))
        val transaction = rpc.transaction("ab".repeat(32))!!
        assertEquals(100L, transaction.blockHeight)
        assertEquals("block-100", transaction.blockHash)
        assertEquals(true, transaction.chainLock)
        assertEquals(100_000uL, transaction.outputs[0].amountSatoshis)
        assertEquals(99_999uL, transaction.outputs[1].amountSatoshis)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(101L, rpc.headHeight())
        assertEquals(true, rpc.chainLocked(100, "block-100"))
        assertEquals("Basic test-credentials", authorization)
    }

    @Test
    fun `Spark-only address response is rejected`() = runTest {
        val client = HttpClient(MockEngine {
            respond(
                """{"result":{"isvalidSpark":true,"address":"sm1test"}}""",
                headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())),
            )
        })
        assertNull(FiroCoreRpc("http://firo", client).validateAddress("sm1test"))
    }

    @Test
    fun `RPC lookup errors return no transaction and fractional satoshis are rejected`() = runTest {
        val missingClient = HttpClient(MockEngine {
            respond("""{"error":{"code":-5,"message":"No such transaction"}}""")
        })
        assertNull(FiroCoreRpc("http://firo", missingClient).transaction("ab".repeat(32)))

        val malformedClient = HttpClient(MockEngine {
            respond(
                """{"result":{"txid":"${"ab".repeat(32)}","vout":[{"n":0,"value":0.000000001,"scriptPubKey":{"hex":"51"}}]}}""",
                headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())),
            )
        })
        assertFailsWith<ArithmeticException> {
            FiroCoreRpc("http://firo", malformedClient).transaction("ab".repeat(32))
        }
    }
}
