package p2pgate.rosen.offchain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun `unspent boxes of an address are read page by page, newest first`() = runBlocking {
        for (count in listOf(0, 1, 100, 250)) {
            val boxes = (0 until count).map { boxJson(it, DUST) }
            withNode(boxes) { node, requests ->
                val ids = node.unspentByAddress("addr").toList().map { it.jsonObject.getValue("boxId").jsonPrimitive.content }
                assertEquals((0 until count).reversed().map(::boxId), ids)
                assertEquals(count / 100 + 1, requests.size)
            }
        }
    }

    @Test
    fun `funding is found behind dust`() = runBlocking {
        val newerDust = listOf(boxJson(0, 5_000_000)) + (1..150).map { boxJson(it, DUST) }
        withNode(newerDust) { node, requests ->
            assertEquals(boxId(0), RosenNodeChainGateway(node).fundingBox("addr", 2_000_000).id)
            assertEquals(2, requests.size)
        }
        val olderDust = (0 until 150).map { boxJson(it, DUST) } + boxJson(150, 5_000_000) + (151..160).map { boxJson(it, DUST) }
        withNode(olderDust) { node, requests ->
            assertEquals(boxId(150), RosenNodeChainGateway(node).fundingBox("addr", 2_000_000).id)
            assertEquals(1, requests.size, "older dust must not add requests")
        }
        withNode((0 until 150).map { boxJson(it, DUST) }) { node, _ ->
            assertFailsWith<IllegalStateException> { RosenNodeChainGateway(node).fundingBox("addr", 2_000_000) }
        }
        Unit
    }

    /** Serves [boxes], given oldest first, with the defaults of the Ergo node: offset 0, limit 5, newest first. */
    private suspend fun withNode(boxes: List<String>, block: suspend (RosenErgoNode, List<String>) -> Unit) {
        val requests = mutableListOf<String>()
        val client = HttpClient(MockEngine { request ->
            assertEquals("/blockchain/box/unspent/byAddress/addr", request.url.encodedPath)
            requests += request.url.encodedQuery
            val query = request.url.parameters
            val sorted = if (query["sortDirection"]?.lowercase() == "asc") boxes else boxes.reversed()
            val page = sorted.drop(query["offset"]?.toInt() ?: 0).take(query["limit"]?.toInt() ?: 5)
            respond(page.joinToString(",", "[", "]"), headers = headersOf("Content-Type", ContentType.Application.Json.toString()))
        })
        try {
            block(RosenErgoNode("http://node", client), requests)
        } finally {
            client.close()
        }
    }

    private fun boxId(index: Int) = index.toString(16).padStart(64, '0')

    private fun boxJson(index: Int, value: Long) =
        """{"boxId":"${boxId(index)}","transactionId":"${boxId(index)}","value":$value,"ergoTree":"0008d3","creationHeight":$index,"assets":[],"additionalRegisters":{}}"""

    private companion object {
        const val DUST = 100_000L
    }
}
