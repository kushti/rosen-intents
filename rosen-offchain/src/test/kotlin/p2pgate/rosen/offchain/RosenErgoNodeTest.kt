package p2pgate.rosen.offchain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RosenErgoNodeTest {
    @Test
    fun `unspent polling uses the UTXO with pool endpoint`() = runBlocking {
        val paths = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            if (paths.size == 1) {
                respond("not found", HttpStatusCode.NotFound)
            } else {
                respond("""{"boxId":"box","value":1000000}""", headers = headersOf("Content-Type", ContentType.Application.Json.toString()))
            }
        })
        try {
            val node = RosenErgoNode("http://node", client)
            val boxes = node.waitForUnspent(listOf("box"), timeoutMs = 1_000, pollMs = 1)
            assertEquals(1_000_000, boxes.getValue("box").getValue("value").jsonPrimitive.content.toInt())
            assertTrue(paths.all { it == "/utxo/withPool/byId/box" })
        } finally {
            client.close()
        }
    }

    @Test
    fun `nullable lookups and unconfirmed box fallback preserve endpoint behavior`() = runBlocking {
        val paths = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            paths += request.url.encodedPath
            when (request.url.encodedPath) {
                "/transactions/unconfirmed/outputs/byBoxId/box" -> respond(
                    """{"boxId":"box","value":2000000}""",
                    headers = headersOf("Content-Type", ContentType.Application.Json.toString()),
                )
                else -> respond("not found", HttpStatusCode.NotFound)
            }
        })
        try {
            val node = RosenErgoNode("http://node", client)
            assertEquals(null, node.transactionById("missing"))
            assertEquals(2_000_000, node.boxById("box").getValue("value").jsonPrimitive.content.toInt())
            assertEquals(listOf(
                "/blockchain/transaction/byId/missing",
                "/blockchain/box/byId/box",
                "/transactions/unconfirmed/outputs/byBoxId/box",
            ), paths)
        } finally {
            client.close()
        }
    }
}
