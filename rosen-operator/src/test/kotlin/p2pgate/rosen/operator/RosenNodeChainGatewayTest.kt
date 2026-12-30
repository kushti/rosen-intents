package p2pgate.rosen.operator

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import sigmastate.crypto.DLogProtocol

class RosenNodeChainGatewayTest {
    @Test
    fun `node HTTP block parsing funding confirmation and submission share one model`() = runTest {
        val tree = SigmaBridge.avlEmptyInsertOnly(40, 32).tree()
        val publicKey = RosenSchnorr.publicKey(java.math.BigInteger.TEN)
        val ergoTree = SigmaBridge.p2pkTree(DLogProtocol.DLogProverInput(java.math.BigInteger.TEN).publicImage())
        val registers = mapOf(
            "R4" to SigmaBridge.serializeConstant(SigmaBridge.bytesCollConst(listOf(publicKey))).toHex(),
            "R5" to SigmaBridge.serializeConstant(SigmaBridge.avlConst(tree)).toHex(),
            "R6" to SigmaBridge.serializeConstant(SigmaBridge.longCollConst(listOf(8, 5, 180))).toHex(),
            "R7" to SigmaBridge.serializeConstant(SigmaBridge.bytesConst(ByteArray(32) { 3 })).toHex(),
            "R8" to SigmaBridge.serializeConstant(SigmaBridge.geConst(SigmaBridge.groupElement(publicKey))).toHex(),
        )
        val box = boxJson("output", ergoTree.bytes().toHex(), registers)
        val input = boxJson("input", ergoTree.bytes().toHex(), registers)
        val context = mapOf(
            "0" to SigmaBridge.serializeConstant(SigmaBridge.byteConst(10)).toHex(),
            "2" to SigmaBridge.serializeConstant(SigmaBridge.bytesConst(ByteArray(32) { 4 })).toHex(),
            "5" to SigmaBridge.serializeConstant(SigmaBridge.bytesCollConst(listOf(ByteArray(65) { 5 }))).toHex(),
        ).entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
        val signedInput = """{"boxId":"input","spendingProof":{"proofBytes":"","extension":{$context}}}"""
        val block = """{"headerId":"block-1","transactions":[{"id":"tx-id","inputs":[$signedInput],"dataInputs":[{"boxId":"input"}],"outputs":[$box]}],"blockVersion":4,"size":1}"""
        var submitted = ""
        val client = HttpClient(MockEngine { request ->
            val path = request.url.encodedPath
            val body = when {
                path == "/info" -> """{"fullHeight":1}"""
                path == "/blocks/at/1" -> """["block-1"]"""
                path == "/blocks/block-1/header" -> """{"id":"block-1","parentId":"parent","height":1}"""
                path == "/blocks/block-1/transactions" -> block
                path == "/blockchain/box/byId/input" -> input
                path == "/blockchain/box/unspent/byAddress/addr" -> "[$box]"
                path == "/blockchain/transaction/byId/tx-id" -> """{"id":"tx-id"}"""
                path == "/transactions" -> {
                    submitted = request.body.toString()
                    "\"tx-id\""
                }
                else -> return@MockEngine respond("missing $path", HttpStatusCode.NotFound)
            }
            respond(body, headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val node = RosenErgoNode("http://node", client)
        val gateway = RosenNodeChainGateway(node)
        val parsed = gateway.blockAt(1)
        assertEquals("parent", parsed.parentId)
        val transaction = parsed.transactions.single()
        assertEquals("tx-id", transaction.id)
        assertEquals(10, transaction.context[0]?.get(0)?.firstOrNull()?.toInt())
        assertEquals(65, transaction.signatureLists[0]?.get(5)?.single()?.size)
        assertEquals(8L, transaction.outputs.single().longs(6)[0])
        assertEquals(SigmaBridge.avlDigest(tree).toHex(), transaction.outputs.single().tree(5).toHex())
        assertEquals(publicKey.toHex(), transaction.outputs.single().group(8).toHex())
        assertEquals("output", gateway.fundingBox("addr", 1_000_000).id)
        assertNotNull(node.transactionById("tx-id"))
        assertEquals("tx-id", node.submitTransaction("{\"id\":\"tx-id\"}"))
        assertTrue(submitted.contains("tx-id"))
        node.close()
    }

    @Test
    fun `empty byte collections preserve their serialized type`() {
        val bytes = SigmaNodeParsing.register("0e00")
        assertTrue(bytes is BytesValue && bytes.bytes.isEmpty())
        val nested = SigmaNodeParsing.register("1a00")
        assertTrue(nested is BytesListValue && nested.values.isEmpty())
    }

    @Test
    fun `values of other types keep their serialized bytes`() {
        val longs = "11020406"
        val ints = "10020406"
        val tuples = "0c4058011c0202"
        val nestedLongs = "1d01020406"
        val groupGenerator = "82"
        listOf(longs, ints, tuples, nestedLongs, groupGenerator).forEach { variable ->
            assertNull(SigmaNodeParsing.byteList(variable))
            assertContentEquals(variable.hexToBytes(), SigmaNodeParsing.scalar(variable))
        }
        listOf(ints, tuples, nestedLongs, groupGenerator).forEach { register ->
            assertContentEquals(register.hexToBytes(), (SigmaNodeParsing.register(register) as BytesValue).bytes)
        }
    }

    private fun boxJson(id: String, tree: String, registers: Map<String, String>) = """
        {"boxId":"$id","value":2000000,"creationHeight":1,"transactionId":"tx-id","ergoTree":"$tree",
        "assets":[],"additionalRegisters":{${registers.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }}}}
    """.trimIndent()
}
