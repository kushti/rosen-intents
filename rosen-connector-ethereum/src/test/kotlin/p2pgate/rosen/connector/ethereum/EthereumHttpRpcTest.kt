package p2pgate.rosen.connector.ethereum

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.evidence.ChainBlockRef

class EthereumHttpRpcTest {
    @Test
    fun `HTTP adapter decodes native transfer logs and chain id`() = runTest {
        val address = "11".repeat(20)
        val token = "22".repeat(20)
        val transfer = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
        val client = HttpClient(MockEngine { request ->
            val body = (request.body as io.ktor.http.content.TextContent).text
            val result = when {
                "eth_getTransactionByHash" in body -> """{"to":"0x$address","value":"0x186a0","blockNumber":"0x64","blockHash":"block-100"}"""
                "eth_getTransactionReceipt" in body -> """{"status":"0x1","logs":[{"address":"0x$token","topics":["$transfer","00","${"00".repeat(24)}$address"],"data":"0x186a0","logIndex":"0x1"},{"address":"0x$token","topics":["00"],"data":"0x0","logIndex":"0x2"}]}"""
                "eth_getBlockByNumber" in body -> """{"hash":"block-100"}"""
                "eth_blockNumber" in body -> """"0x65""""
                "eth_chainId" in body -> """"0x6""""
                else -> error("unexpected $body")
            }
            respond("{\"result\":$result}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val rpc = EthereumHttpRpc("http://ethereum", client)
        val transaction = rpc.transaction("ab".repeat(32))!!
        assertEquals(true, transaction.success)
        assertEquals(address, transaction.nativeRecipient)
        assertEquals(100_000uL, transaction.nativeAmount)
        assertEquals(100L, transaction.blockHeight)
        assertEquals(1, transaction.logs.size)
        assertEquals(token, transaction.logs.single().contractAddress)
        assertEquals(address, transaction.logs.single().recipient)
        assertEquals(100_000uL, transaction.logs.single().amount)
        assertEquals(1L, transaction.logs.single().logIndex)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(101L, rpc.headHeight())
        assertEquals(6uL, rpc.networkChainId())
    }
}
