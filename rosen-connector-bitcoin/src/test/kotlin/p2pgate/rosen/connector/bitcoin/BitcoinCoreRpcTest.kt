package p2pgate.rosen.connector.bitcoin

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.evidence.ChainBlockRef

class BitcoinCoreRpcTest {
    @Test
    fun `HTTP adapter validates address and decodes outputs and blocks`() = runTest {
        val client = HttpClient(MockEngine { request ->
            val body = (request.body as io.ktor.http.content.TextContent).text
            val result = when {
                "\"method\":\"validateaddress\"" in body -> """{"isvalid":true,"scriptPubKey":"51"}"""
                "\"method\":\"getrawtransaction\"" in body -> """{"blockhash":"block-100","vout":[{"n":0,"value":0.001,"scriptPubKey":{"hex":"51"}},{"n":1,"value":0.00099999,"scriptPubKey":{"hex":"00"}}]}"""
                "\"method\":\"getblockhash\"" in body -> """"block-100""""
                "\"method\":\"getblock\"" in body -> """{"height":100,"hash":"block-100"}"""
                "\"method\":\"getblockchaininfo\"" in body -> """{"blocks":101}"""
                else -> error("unexpected request $body")
            }
            respond("{\"result\":$result}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val rpc = BitcoinCoreRpc("http://bitcoin", client)
        assertEquals("51", rpc.validateAddress("address"))
        val transaction = rpc.transaction("ab".repeat(32))!!
        assertEquals(100L, transaction.blockHeight)
        assertEquals("block-100", transaction.blockHash)
        assertEquals(100_000uL, transaction.outputs[0].amountSatoshis)
        assertEquals(99_999uL, transaction.outputs[1].amountSatoshis)
        assertEquals("51", transaction.outputs[0].scriptPubKey)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(101L, rpc.headHeight())
    }
}
