package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenNodeChainGateway
import kotlin.test.Test
import kotlin.test.assertEquals

class NodeServiceFundingProviderTest {
    @Test
    fun `dust sent to the funding address does not hide usable boxes`() = runBlocking {
        val oldest = boxJson(0, 5_000_000)
        val dust = (1..150).map { boxJson(it, 100_000) }
        val behindDust = boxJson(151, 6_000_000)
        val newestDust = (152..160).map { boxJson(it, 100_000) }
        val boxes = listOf(oldest) + dust + behindDust + newestDust
        // The defaults of the Ergo node: offset 0, limit 5, newest first.
        val client = HttpClient(MockEngine { request ->
            val query = request.url.parameters
            val sorted = if (query["sortDirection"]?.lowercase() == "asc") boxes else boxes.reversed()
            val page = sorted.drop(query["offset"]?.toInt() ?: 0).take(query["limit"]?.toInt() ?: 5)
            respond(page.joinToString(",", "[", "]"), headers = headersOf("Content-Type", ContentType.Application.Json.toString()))
        })
        try {
            val node = RosenErgoNode("http://node", client)
            val provider = NodeServiceFundingProvider(node, RosenNodeChainGateway(node), "addr")
            assertEquals(boxId(151), provider.fundingBox(1_000_000, emptySet()).id)
            assertEquals(boxId(0), provider.fundingBox(1_000_000, setOf(boxId(151))).id)
        } finally {
            client.close()
        }
    }

    private fun boxId(index: Int) = index.toString(16).padStart(64, '0')

    private fun boxJson(index: Int, value: Long) =
        """{"boxId":"${boxId(index)}","transactionId":"${boxId(index)}","value":$value,"ergoTree":"0008d3","creationHeight":$index,"assets":[],"additionalRegisters":{}}"""
}
