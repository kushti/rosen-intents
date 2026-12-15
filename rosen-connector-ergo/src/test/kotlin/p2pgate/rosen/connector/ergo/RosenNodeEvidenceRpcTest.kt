package p2pgate.rosen.connector.ergo

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.offchain.RosenErgoNode

class RosenNodeEvidenceRpcTest {
    @Test
    fun `node transaction adapter decodes outputs and inclusion metadata`() = runTest {
        val client = HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/blockchain/transaction/byId/tx" -> """{"inclusionHeight":100,"blockId":"block-100","outputs":[{"ergoTree":"00","value":100000,"assets":[{"tokenId":"ab","amount":5}]}]}"""
                "/blocks/at/100" -> """["block-100"]"""
                "/info" -> """{"fullHeight":101}"""
                else -> error("unexpected ${request.url.encodedPath}")
            }
            respond(body, headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val node = RosenErgoNode("http://node", client)
        val rpc = RosenNodeEvidenceRpc(node)
        val transaction = rpc.transaction("tx")!!
        assertEquals(100L, transaction.blockHeight)
        assertEquals("block-100", transaction.blockHash)
        assertEquals("00", transaction.outputs.single().propositionBytes)
        assertEquals(100_000uL, transaction.outputs.single().value)
        assertEquals("ab", transaction.outputs.single().tokens.single().id)
        assertEquals(ChainBlockRef(100, "block-100"), rpc.blockAt(100))
        assertEquals(101L, rpc.headHeight())
        node.close()
    }
}
