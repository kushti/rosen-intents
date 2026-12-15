package p2pgate.rosen.connector.tron

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.offchain.toHex

class TronHttpRpcTest {
    @Test
    fun `HTTP adapter decodes native transfer logs and block metadata`() = runTest {
        val address = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"
        val hex = TronAddress.decode(address).toHex()
        val transfer = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            val body = when (path) {
                "/wallet/gettransactionbyid" -> """{"raw_data":{"contract":[{"type":"TransferContract","parameter":{"value":{"to_address":"$hex","amount":100000}}}]}}"""
                "/wallet/gettransactioninfobyid" -> """{"ret":[{"contractRet":"SUCCESS"}],"blockNumber":100,"blockHash":"block-100","log":[{"address":"$hex","topics":["$transfer","00","${"00".repeat(20)}$hex"],"data":"0x186a0","logIndex":1},{"address":"$hex","topics":["00"],"data":"0x0","logIndex":2}]}"""
                "/wallet/getblockbyheight" -> """{"blockID":"block-100"}"""
                "/wallet/getnowblock" -> """{"block_header":{"raw_data":{"number":101}}}"""
                else -> error("unexpected $path")
            }
            respond(body, headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val rpc = TronHttpRpc("http://tron", client)
        val transaction = rpc.transaction("ab".repeat(32))!!
        assertEquals(true, transaction.success)
        assertEquals(hex, transaction.nativeRecipient)
        assertEquals(100_000uL, transaction.nativeAmount)
        assertEquals(100L, transaction.blockHeight)
        assertEquals(1, transaction.logs.size)
        assertEquals(hex.takeLast(40), transaction.logs.single().recipient)
        assertEquals(100_000uL, transaction.logs.single().amount)
        assertEquals(1L, transaction.logs.single().logIndex)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(101L, rpc.headHeight())
    }
}
