package p2pgate.rosen.service.live

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import java.math.BigInteger
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import p2pgate.monero.Keccak256
import p2pgate.rosen.evidence.JsonRpcHttpClient
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class SepoliaWalletTest {
    @Test
    fun `address and typed transaction signature are deterministic`() = runTest {
        var raw = ""
        val client = HttpClient(MockEngine { request ->
            val body = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val method = Json.parseToJsonElement(body).jsonObject.getValue("method").jsonPrimitive.content
            val result = when (method) {
                "eth_getTransactionCount" -> "0x0"
                "eth_estimateGas" -> "0x5208"
                "eth_maxPriorityFeePerGas" -> "0x3b9aca00"
                "eth_sendRawTransaction" -> {
                    val params = Json.parseToJsonElement(body).jsonObject.getValue("params")
                    raw = params.jsonArray[0].jsonPrimitive.content
                    "0x" + Keccak256.digest(raw.removePrefix("0x02").hexToBytes()).toHex()
                }
                else -> error("unexpected $method")
            }
            respond("""{"jsonrpc":"2.0","id":"rosen","result":"$result"}""", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val wallet = SepoliaWallet(BigInteger.ONE, JsonRpcHttpClient("http://sepolia", client))
        assertEquals("7e5f4552091a69125d5dfcb7b8c2659029395bdf", wallet.address)
        val txid = wallet.transferToken("0x7169d38820dfd117c3fa1f22a697dba58d90ba06", wallet.address, BigInteger.valueOf(100_000_000))
        assertEquals("0x" + Keccak256.digest(raw.removePrefix("0x02").hexToBytes()).toHex(), txid)
        assertTrue(raw.startsWith("0x02"))
        client.close()
    }
}
