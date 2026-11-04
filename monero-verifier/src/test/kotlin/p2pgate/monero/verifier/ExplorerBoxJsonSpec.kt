package p2pgate.monero.verifier

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * The explorer-v1 box converter against the *live* api.ergoplatform.com field
 * names (`boxId`, not `id` — the shape that produced an NPE on the first real
 * `deploy-oracle` run, 2026-10-26). Recorded response shape, not invented.
 */
class ExplorerBoxJsonSpec {

    private val json = Json { ignoreUnknownKeys = true }

    private val explorerBox = """
        {
          "boxId": "a4abd0159c83e87df8fccb2556bb6e3bf84f56ead5e54f4acc6cb7aba2c894a7",
          "transactionId": "d06a445dcf13a5b5645c0736efbbbad8af0e3e7379a5e484bb80ca64f4868349",
          "blockId": "36f1c4f1a1a78c1c27b7077bebd7a2b7d8f3f3d7d8846f0be32ea78f7cd70000",
          "index": 0,
          "value": 80000000,
          "creationHeight": 1902888,
          "settlementHeight": 1902888,
          "ergoTree": "0008cd039e15725ff738c4da67cea35c2650ef1825c786e5a40c309843ee651d9dfd65cd",
          "address": "9hfRjFjqpDsXpkLm22uJyxVKhe4AugaVsYJJcmCdvMvhKFETsK6",
          "assets": [
            {"tokenId": "49d260e4276e66e8b22644d5cbaead63910d4b7b857e0f2897034d405d261ddb", "amount": 1}
          ],
          "additionalRegisters": {
            "R4": {"serializedValue": "0e20aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899", "renderedValue": "..."}
          },
          "mainChain": true
        }
    """.trimIndent()

    @Test
    fun `explorer items wrapper is accepted`() {
        val boxes = parseBoxList("""{"items":[$explorerBox]}""")
        assertEquals(1, boxes.size)
        assertEquals("a4abd0159c83e87df8fccb2556bb6e3bf84f56ead5e54f4acc6cb7aba2c894a7", boxes.single().boxId)
    }

    @Test
    fun `bare node array is accepted`() {
        val boxes = parseBoxList("[$explorerBox]")
        assertEquals(1, boxes.size)
        assertEquals("a4abd0159c83e87df8fccb2556bb6e3bf84f56ead5e54f4acc6cb7aba2c894a7", boxes.single().boxId)
    }

    @Test
    fun `live explorer box shape converts to chain data`() {
        val obj = json.parseToJsonElement(explorerBox).jsonObject
        val box = obj.toErgoBoxData()
        assertEquals("a4abd0159c83e87df8fccb2556bb6e3bf84f56ead5e54f4acc6cb7aba2c894a7", box.boxId)
        assertEquals("d06a445dcf13a5b5645c0736efbbbad8af0e3e7379a5e484bb80ca64f4868349", box.transactionId)
        assertEquals(0, box.index)
        assertEquals(80_000_000L, box.value)
        assertEquals(1_902_888, box.creationHeight)
        assertEquals(
            "0008cd039e15725ff738c4da67cea35c2650ef1825c786e5a40c309843ee651d9dfd65cd",
            box.ergoTreeHex,
        )
        assertEquals(
            listOf("49d260e4276e66e8b22644d5cbaead63910d4b7b857e0f2897034d405d261ddb" to 1L),
            box.tokens,
        )
        assertContentEquals(
            hexToBytes("aabbccddeeff00112233445566778899aabbccddeeff00112233445566778899"),
            box.registerBytes(4),
        )
    }
}
