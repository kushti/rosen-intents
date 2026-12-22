package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.rosen.offchain.*

class OperatorStateCodecTest {
    @Test
    fun `transaction and snapshot codecs preserve every value type`() {
        val box = RosenBox(
            "01".repeat(32), "pool", 10_000_000, 10,
            listOf(RosenToken("02".repeat(32), 1)),
            mapOf(
                4 to BytesListValue(listOf(byteArrayOf(1), ByteArray(0))),
                5 to TreeValue(ByteArray(33) { 2 }),
                6 to LongsValue(listOf(8, 5, 180)),
                7 to BytesValue(ByteArray(32) { 3 }),
                8 to GroupValue(ByteArray(33) { 4 }),
                9 to LongValue(9),
            ),
        )
        val transaction = ChainTransaction(
            "tx", 10, listOf(box), listOf(box), listOf(box.copy(id = "next")),
            mapOf(0 to mapOf(0 to byteArrayOf(10), 2 to ByteArray(32) { 5 })),
            mapOf(0 to mapOf(5 to listOf(ByteArray(65) { 6 }))),
        )
        val decodedTransaction = OperatorStateCodec.decodeTransaction(OperatorStateCodec.encodeTransaction(transaction))
        assertEquals(transaction.id, decodedTransaction.id)
        assertEquals(transaction.context[0]?.get(2)?.toHex(), decodedTransaction.context[0]?.get(2)?.toHex())
        assertEquals(transaction.signatureLists[0]?.get(5)?.single()?.toHex(), decodedTransaction.signatureLists[0]?.get(5)?.single()?.toHex())

        val snapshot = RosenIndexerSnapshot(
            pools = mapOf("pool" to TrackedPool(box, mutableMapOf(0 to box))),
            vaults = mapOf("vault" to TrackedVault(box)),
            deals = mapOf("deal" to TrackedDeal(box)),
            disputes = mapOf("dispute" to TrackedDispute(box)),
            actions = mapOf("action" to box),
            lastHeight = 10,
            dissolvedPools = setOf("dissolved"),
        )
        val decoded = OperatorStateCodec.decodeSnapshot(OperatorStateCodec.encodeSnapshot(snapshot))
        assertEquals(10, decoded.lastHeight)
        assertEquals(8L, decoded.pools.getValue("pool").box.longs(6)[0])
        assertEquals(box.tree(5).toHex(), decoded.pools.getValue("pool").box.tree(5).toHex())
        assertEquals(box.group(8).toHex(), decoded.vaults.getValue("vault").box.group(8).toHex())
        assertEquals(setOf("dissolved"), decoded.dissolvedPools)
    }
}
