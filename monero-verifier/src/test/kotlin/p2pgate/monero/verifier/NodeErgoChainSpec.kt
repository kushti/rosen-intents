package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The node-backed [ErgoChain] (`ERGO_CHAIN_SOURCE=node`): the node returns a
 * bare array (no explorer `items` wrapper), and the selector must filter on the
 * configured tree + NFT / token-free funding value.
 */
class NodeErgoChainSpec {

    private val config = TestSupport.config()
    private val fundingAddress = "9hMY9KMoSLS4y15Bc4wk9icAGzNM6sQcL4qB3jW3pbhUHhDxnRH"

    private fun boxJson(
        boxId: String,
        value: Long,
        tree: String,
        tokens: List<Pair<String, Long>> = emptyList(),
    ): String {
        val assets = tokens.joinToString(",") { (id, amount) ->
            """{"tokenId":"$id","amount":$amount}"""
        }
        return """{"boxId":"$boxId","transactionId":"${"bb".repeat(32)}","index":0,""" +
            """"value":$value,"creationHeight":900,"ergoTree":"$tree","assets":[$assets]}"""
    }

    private fun clientFor(body: String, paths: MutableList<String>): HttpClient {
        val engine = MockEngine { request ->
            paths += request.url.encodedPath
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        return HttpClient(engine)
    }

    @Test
    fun `oracle box selection requires the configured tree and NFT`() {
        val decoy = boxJson("cc".repeat(32), 10_000_000L, "00", listOf(config.oracleNftId to 1L))
        val oracle = boxJson("aa".repeat(32), 10_000_000L, config.oracleErgoTreeHex, listOf(config.oracleNftId to 1L))
        val paths = mutableListOf<String>()
        val chain = NodeErgoChain(config, fundingAddress, clientFor("[$decoy,$oracle]", paths))

        val box = chain.currentOracleBox()

        assertEquals("aa".repeat(32), box.boxId)
        assertEquals(listOf("/blockchain/box/unspent/byTokenId/${config.oracleNftId}"), paths)
    }

    @Test
    fun `funding box selection skips token boxes and values below the minimum`() {
        val tokenBox = boxJson(
            "dd".repeat(32), 100_000_000L, TestSupport.oracleP2pkTreeHex,
            listOf("ee".repeat(32) to 1L),
        )
        val tooSmall = boxJson("ff".repeat(32), 1_000_000L, TestSupport.oracleP2pkTreeHex)
        val usable = boxJson("11".repeat(32), 5_000_000L, TestSupport.oracleP2pkTreeHex)
        val paths = mutableListOf<String>()
        val chain = NodeErgoChain(config, fundingAddress, clientFor("[$tokenBox,$tooSmall,$usable]", paths))

        val box = chain.fundingBox(2_000_000L)

        assertEquals("11".repeat(32), box.boxId)
        assertEquals(listOf("/blockchain/box/unspent/byAddress/$fundingAddress"), paths)
    }

    @Test
    fun `height comes from the node info endpoint`() {
        val paths = mutableListOf<String>()
        val chain = NodeErgoChain(config, fundingAddress, clientFor("""{"fullHeight":1906739}""", paths))

        assertEquals(1_906_739, chain.currentHeight())
        assertTrue(paths.single().endsWith("/info"))
    }
}
