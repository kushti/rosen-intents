package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RosenProtocolHelpersTest {
    @Test
    fun `token updates preserve order and remove zero amounts only on request`() {
        val tokens = listOf(RosenToken("a", 1), RosenToken("b", 2), RosenToken("c", 3))

        assertEquals(listOf(RosenToken("a", 1), RosenToken("b", 7), RosenToken("c", 3)), tokens.withTokenDelta(1, 5))
        assertEquals(listOf(RosenToken("a", 1), RosenToken("b", 0), RosenToken("c", 3)), tokens.withTokenAmount(1, 0))
        assertEquals(listOf(RosenToken("a", 1), RosenToken("c", 3)), tokens.withTokenAmount(1, 0, dropZero = true))
        assertFailsWith<IllegalArgumentException> { tokens.withTokenAmount(3, 4) }
    }

    @Test
    fun `settlement distributions preserve fee arithmetic recipient order and shared roles`() {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        val manifest = env.indexer.manifest
        val deal = env.deal(status = 1)
        val source = env.indexer.pools.getValue(env.sourceIdHex).box
        val destination = env.indexer.pools.getValue(env.destinationId.toHex()).box
        val attestation = env.indexer.pools.getValue(env.attestationPoolIdBytes().toHex()).box

        val service = serviceMergeDistribution(manifest, deal, source, destination, attestation)
        assertEquals(listOf(50L, 50L, 50L, 50L), service.map { it.amount })
        assertEquals(200L, service.totalAmount)
        val serviceOutputs = service.toOutputs("service", 1000, deal.token(1).id, manifest.feeOutputNanoErg)
        assertEquals(listOf("service:1", "service:2", "service:3", "service:4"), serviceOutputs.map { it.id })
        assertTrue(service.matches(serviceOutputs, deal.token(1).id, manifest.feeOutputNanoErg))
        assertFalse(service.matches(serviceOutputs.mapIndexed { index, output ->
            if (index == 0) output.copy(value = output.value + 1) else output
        }, deal.token(1).id, manifest.feeOutputNanoErg))

        val payout = userPayoutDistribution(manifest, deal, source, destination, attestation)
        assertEquals(listOf(200L, 200L, 50L, 100L, 99_450L), payout.map { it.amount })
        assertEquals("payout:5", payout.toOutputs("payout", 1000, deal.token(1).id, manifest.feeOutputNanoErg).last().id)

        val shared = serviceMergeDistribution(manifest, deal, source, source, source)
        assertEquals(1, shared.take(3).map { it.recipient.toHex() }.distinct().size)
    }
}
