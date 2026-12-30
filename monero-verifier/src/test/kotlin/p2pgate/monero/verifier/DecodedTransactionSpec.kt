package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** `parseDecodedTransaction`: the `as_json` text of the daemon's `/get_transactions`. */
class DecodedTransactionSpec {
    private val key1 = "1a".repeat(32)
    private val key2 = "2B".repeat(32)

    @Test
    fun `reads unlock time and both output target forms`() {
        val tagged = """{"version":2,"unlock_time":0,"vin":[],"vout":[
            {"amount":0,"target":{"tagged_key":{"key":"$key1","view_tag":"a1"}}},
            {"amount":0,"target":{"tagged_key":{"key":"$key2","view_tag":"b2"}}}],"extra":[]}"""
        val first = parseDecodedTransaction(tagged)
        assertEquals(0uL, first.unlockTime)
        assertEquals(listOf(key1, key2.lowercase()), first.outputKeys)
        assertEquals(listOf<Int?>(0xa1, 0xb2), first.viewTags)
        assertEquals(0, first.extra.size)

        val plain = """{"version":2,"unlock_time":18446744073709551615,"vin":[],"vout":[{"amount":0,"target":{"key":"$key1"}}],"extra":[1,255,0]}"""
        val second = parseDecodedTransaction(plain)
        assertEquals(ULong.MAX_VALUE, second.unlockTime)
        assertEquals(listOf(key1), second.outputKeys)
        assertEquals(listOf<Int?>(null), second.viewTags)
        assertEquals(listOf<Byte>(1, -1, 0), second.extra.toList())
    }

    @Test
    fun `a transaction it cannot read is an error and never an empty result`() {
        listOf(
            "not json",
            """{"vout":[{"target":{"key":"$key1"}}],"extra":[]}""",
            """{"unlock_time":0,"extra":[]}""",
            """{"unlock_time":0,"vout":[],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"amount":0}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"script":"00"}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"abcd"}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"${"zz".repeat(32)}"}}],"extra":[]}""",
            """{"unlock_time":-1,"vout":[{"target":{"key":"$key1"}}],"extra":[]}""",
            // Both target forms at once, and a key that is not a JSON string.
            """{"unlock_time":0,"vout":[{"target":{"key":"$key1","tagged_key":{"key":"$key1","view_tag":"a1"}}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":${"1".repeat(64)}}}],"extra":[]}""",
            // A view tag that is not one byte of hex, a tagged key with more in it, and an unreadable extra.
            """{"unlock_time":0,"vout":[{"target":{"tagged_key":{"key":"$key1","view_tag":"a"}}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"tagged_key":{"key":"$key1","view_tag":"zz"}}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"tagged_key":{"key":"$key1"}}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"tagged_key":{"key":"$key1","view_tag":"a1","more":1}}}],"extra":[]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"$key1"}}]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"$key1"}}],"extra":[256]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"$key1"}}],"extra":["1"]}""",
            """{"unlock_time":0,"vout":[{"target":{"key":"$key1"}}],"extra":"01"}""",
        ).forEach { text -> assertFailsWith<MoneroRpcException>(text) { parseDecodedTransaction(text) } }
    }

    private fun daemon(blockAnswer: String) = HttpMoneroDaemonRpc(
        "http://monerod",
        HttpClient(MockEngine { request ->
            val body = (request.body as io.ktor.http.content.TextContent).text
            check("\"method\":\"get_block\"" in body && "\"height\":100" in body) { "unexpected request $body" }
            respond("{\"result\":$blockAnswer}", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        }),
    )

    @Test
    fun `a block is read with its hash and its transactions from one answer`() = runBlocking {
        val block = daemon(
            """{"block_header":{"height":100,"hash":"$key1"},"miner_tx_hash":"${"0c".repeat(32)}","tx_hashes":["$key2"]}""",
        ).getBlockByHeight(100)
        assertEquals(100L, block.height)
        assertEquals(key1, block.hash)
        assertEquals(listOf("0c".repeat(32), key2.lowercase()), block.txHashes)

        // The daemon leaves `tx_hashes` out of a block that holds only its miner transaction.
        val minerOnly = daemon("""{"block_header":{"height":100,"hash":"$key1"},"miner_tx_hash":"${"0c".repeat(32)}"}""").getBlockByHeight(100)
        assertEquals(listOf("0c".repeat(32)), minerOnly.txHashes)
    }

    @Test
    fun `a block answer that cannot be read is an error`() {
        listOf(
            """{"miner_tx_hash":"$key1"}""",
            """{"block_header":{"height":101,"hash":"$key1"}}""",
            """{"block_header":{"height":100}}""",
            """{"block_header":{"height":100,"hash":"$key1"},"tx_hashes":"$key2"}""",
            """{"block_header":{"height":100,"hash":"$key1"},"tx_hashes":[7]}""",
        ).forEach { answer -> assertFailsWith<MoneroRpcException>(answer) { runBlocking { daemon(answer).getBlockByHeight(100) } } }
    }
}
