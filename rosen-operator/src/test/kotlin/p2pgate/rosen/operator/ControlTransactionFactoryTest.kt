package p2pgate.rosen.operator

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.DissolveStamp

class ControlTransactionFactoryTest {
    @Test
    fun `dissolution signs current tracker and prepares deterministic funded transaction`() = kotlinx.coroutines.test.runTest {
        val env = DissolutionFactoryEnvironment()
        val local = env.factory.dissolveStamp(10)
        assertEquals(env.tracker.id, local.trackerBoxId)
        assertTrue(RosenSchnorr.verify(env.keys[0], RosenProtocol.dissolveMessage(env.poolId.hexToBytes(), env.tracker.id.hexToBytes()), local.signature.hexToBytes()))

        val stamps = listOf(4, 2, 0, 3, 1).map(env::stamp)
        val first = env.factory.dissolvePool(stamps, 10)
        val second = env.factory.dissolvePool(stamps, 10)
        assertEquals(first.id, second.id)
        assertContentEquals(byteArrayOf(0, 1, 2, 3, 4), first.context.getValue(0).getValue(1))
        assertEquals(11, first.inputs.size)
        assertEquals(12, first.outputs.size)
        assertEquals(first.inputs.sumOf { it.value }, first.outputs.sumOf { it.value })
        assertEquals(first.inputs[2].scriptHash, first.outputs[9].scriptHash)
        assertEquals(first.inputs[2].tokens, first.outputs[9].tokens)
        assertEquals(first.inputs[2].value, first.outputs[9].value)
        assertTrue(first.outputs.take(8).all { it.tokens == listOf(RosenToken(env.manifest.rsnTokenId, 50_000)) })

        assertFailsWith<IllegalArgumentException> { env.factory.dissolveStamp(11) }
        assertFailsWith<IllegalArgumentException> { env.factory.dissolvePool(List(5) { env.stamp(0) }, 10) }
        assertFailsWith<IllegalArgumentException> {
            env.factory.dissolvePool(stamps.dropLast(1) + env.stamp(1).copy(trackerBoxId = "08".repeat(32)), 10)
        }
    }
}

private class DissolutionFactoryEnvironment {
    private val secrets = List(8) { BigInteger.valueOf(it + 1L) }
    val keys = secrets.map(RosenSchnorr::publicKey)
    val poolId = "01".repeat(32)
    private val dissolveNft = "1a".repeat(32)
    val manifest = operatorTestManifest().copy(
        actionScripts = mapOf(dissolveNft to "dissolve"),
        dissolveActionNft = dissolveNft,
    )
    private val fundingTree = SigmaBridge.p2pkTree(keys[0])
    private val fundingHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()
    val tracker = RosenBox(
        "09".repeat(32), "pool", 10_000_000, 10,
        listOf(RosenToken(poolId, 1), RosenToken("02".repeat(32), 100)),
        mapOf(
            4 to BytesListValue(keys),
            6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000)),
            7 to BytesValue(fundingHash.hexToBytes()),
            8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
            9 to BytesListValue(listOf("03".repeat(32).hexToBytes(), "02".repeat(32).hexToBytes())),
        ),
    )
    private val permits = keys.indices.associateWith { index ->
        RosenBox(
            "permit-$index", "permit", 501_000_000, 10,
            listOf(RosenToken("03".repeat(32), 1), RosenToken(manifest.rsnTokenId, 50_000)),
            mapOf(
                4 to BytesValue(keys[index]), 5 to BytesValue(poolId.hexToBytes()), 6 to LongValue(index.toLong()),
            ),
        )
    }
    val funding = RosenBox("funding", fundingHash, 2_000_000, 10, emptyList(), emptyMap())
    private val indexer = RosenIndexer(manifest).also { indexer ->
        indexer.restore(RosenIndexerSnapshot(
            pools = mapOf(poolId to TrackedPool(tracker, permits.toMutableMap())),
            vaults = emptyMap(), deals = emptyMap(), disputes = emptyMap(), actions = emptyMap(), lastHeight = 10,
        ))
        indexer.registerActionGenesis(
            RosenBox("dissolve-action", "dissolve", 1_000_000, 10, listOf(RosenToken(dissolveNft, 1)), emptyMap()),
            dissolveNft,
        )
    }
    val factory = DefaultControlTransactionFactory(
        indexer, poolId, 0, FundingProvider { funding }, EvidencePolicy { _, _ -> },
        PoolAvlRegistry(manifest), secrets[0],
    )

    fun stamp(index: Int): DissolveStamp {
        val signature = RosenSchnorr.sign(secrets[index], RosenProtocol.dissolveMessage(poolId.hexToBytes(), tracker.id.hexToBytes()))
        return DissolveStamp(manifest.deploymentId.toHex(), poolId, tracker.id, index, signature.toHex())
    }
}
