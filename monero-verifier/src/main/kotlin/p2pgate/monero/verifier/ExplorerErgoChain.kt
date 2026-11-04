package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.ergoplatform.appkit.RestApiErgoClient
import org.ergoplatform.appkit.SignedTransaction

/**
 * The deployment [ErgoChain] (§4.5): explorer-first box lookup (matching
 * p2pgate's `ExplorerChainSource`), broadcast through the node via appkit's
 * REST client. Tests never touch this class — they fake [ErgoChain].
 */
class ExplorerErgoChain(
    private val config: Config,
    /** P2PK address of the oracle key, the funding/fee boxes' home. */
    private val fundingAddress: String,
    private val client: HttpClient,
) : ErgoChain {

    private val json = Json { ignoreUnknownKeys = true }

    override fun currentOracleBox(): ErgoBoxData = runBlocking {
        val body = client.get("${config.ergoExplorerUrl}/api/v1/boxes/unspent/byTokenId/${config.oracleNftId}").bodyAsText()
        val boxes = parseBoxList(body)
        boxes.firstOrNull()
            ?: throw IllegalStateException("no unspent box carries the oracle NFT")
    }

    override fun fundingBox(minValueNanoErg: Long): ErgoBoxData = runBlocking {
        val body = client.get("${config.ergoExplorerUrl}/api/v1/boxes/unspent/byAddress/$fundingAddress").bodyAsText()
        parseBoxList(body)
            .firstOrNull { it.tokens.isEmpty() && it.value >= minValueNanoErg }
            ?: throw IllegalStateException("no funding box with at least $minValueNanoErg nanoERG at the oracle address")
    }

    override fun currentHeight(): Int = runBlocking {
        val body = client.get("${config.ergoNodeUrl}/info").bodyAsText()
        json.parseToJsonElement(body).jsonObject["fullHeight"]!!.jsonPrimitive.long.toInt()
    }

    override fun broadcast(tx: SignedTransaction): String =
        RestApiErgoClient.createWithoutExplorer(config.ergoNodeUrl, Poster.NETWORK_TYPE, "").execute { ctx ->
            ctx.sendTransaction(tx)
        }
}
