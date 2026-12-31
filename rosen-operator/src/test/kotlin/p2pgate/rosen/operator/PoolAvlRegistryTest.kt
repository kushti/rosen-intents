package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

class PoolAvlRegistryTest {
    @Test
    fun `registry replays pool genesis and dispute insertion`() {
        val manifest = operatorTestManifest().copy(openDisputeActionNft = "open", actionScripts = mapOf("open" to "open"))
        val registry = PoolAvlRegistry(manifest)
        val genesis = operatorPoolGenesis(manifest)
        registry.apply(genesis)
        val tracker = genesis.outputs.single().copy(
            tokens = listOf(genesis.outputs.single().tokens[0], genesis.outputs.single().tokens[1], genesis.outputs.single().tokens[2].copy(amount = 0)),
            registers = genesis.outputs.single().registers + (4 to BytesListValue(List(8) { ByteArray(33) { 1 } })) +
                (6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000))),
        )
        val poolId = tracker.token(0).id
        val vaultId = ByteArray(32) { 5 }
        val deal = RosenBox(
            "ab".repeat(32), "deal", 5_000_000, 10, emptyList(),
            mapOf(
                6 to BytesListValue(listOf(vaultId, poolId.hexToBytes(), poolId.hexToBytes(), poolId.hexToBytes(), ByteArray(32) { 8 })),
                7 to LongsValue(listOf(0, 100_000, 800, 0, 1100, 2_000_000, 0)),
                8 to BytesValue(ByteArray(0)),
            ),
        )
        val key = vaultId + java.nio.ByteBuffer.allocate(8).putLong(0).array()
        val origin = deal.id.hexToBytes()
        val helper = SigmaBridge.avlEmptyInsertOnly(40, 32)
        helper.insert(key, origin)
        val updated = helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest()))
        val action = RosenBox("action", "open", 1_000_000, 10, listOf(RosenToken("open", 1)), emptyMap())
        val transaction = ChainTransaction(
            "open-tx", 10, listOf(deal, deal, action, tracker), emptyList(),
            listOf(tracker.copy(id = "tracker-next", registers = tracker.registers + (5 to TreeValue(SigmaBridge.avlDigest(updated))))),
            context = mapOf(0 to mapOf(4 to byteArrayOf(0), 12 to byteArrayOf(0))),
        )
        registry.apply(transaction)
        assertTrue(SigmaBridge.avlDigest(registry.helper(poolId).tree().updateDigest(SigmaBridge.collFrom(registry.helper(poolId).digest()))).contentEquals(SigmaBridge.avlDigest(updated)))
    }
}
