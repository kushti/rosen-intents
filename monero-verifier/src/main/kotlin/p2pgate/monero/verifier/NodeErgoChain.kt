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
 * Node-only [ErgoChain] (`phase-1-monero-oracle.md` §4.5): box lookup through
 * the Ergo node's `/blockchain/box/unspent/...` endpoints, height through
 * `/info`, broadcast through appkit's node-only client. Selected with
 * `ERGO_CHAIN_SOURCE=node`; the explorer is then only a config fallback and is
 * never queried.
 *
 * The node returns a bare JSON array (the explorer wraps it in `items`), which
 * [parseBoxList] normalises.
 */
class NodeErgoChain(
    private val config: Config,
    /** P2PK address of the oracle key, the funding/fee boxes' home. */
    private val fundingAddress: String,
    private val client: HttpClient,
) : ErgoChain {

    private val json = Json { ignoreUnknownKeys = true }

    override fun currentOracleBox(): ErgoBoxData = runBlocking {
        val boxes = fetchBoxes("/blockchain/box/unspent/byTokenId/${config.oracleNftId}")
        boxes.firstOrNull { box ->
            box.ergoTreeHex.equals(config.oracleErgoTreeHex, ignoreCase = true) &&
                box.tokens.any { (id, amount) ->
                    id.equals(config.oracleNftId, ignoreCase = true) && amount == 1L
                }
        } ?: throw IllegalStateException(
            "no unspent box carrying ${config.oracleNftId} with the configured oracle tree",
        )
    }

    override fun fundingBox(minValueNanoErg: Long): ErgoBoxData = runBlocking {
        fetchBoxes("/blockchain/box/unspent/byAddress/$fundingAddress")
            .firstOrNull { it.tokens.isEmpty() && it.value >= minValueNanoErg }
            ?: throw IllegalStateException(
                "no funding box with at least $minValueNanoErg nanoERG at $fundingAddress",
            )
    }

    override fun currentHeight(): Int = runBlocking {
        val body = client.get("${config.ergoNodeUrl}/info").bodyAsText()
        json.parseToJsonElement(body).jsonObject["fullHeight"]!!.jsonPrimitive.long.toInt()
    }

    override fun broadcast(tx: SignedTransaction): String =
        RestApiErgoClient.createWithoutExplorer(config.ergoNodeUrl, Poster.NETWORK_TYPE, "").execute { ctx ->
            ctx.sendTransaction(tx)
        }

    private suspend fun fetchBoxes(path: String): List<ErgoBoxData> =
        parseBoxList(client.get("${config.ergoNodeUrl}$path").bodyAsText())
}
