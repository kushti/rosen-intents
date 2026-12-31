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

    @Test
    fun `settlement distributions match compiled contracts for payouts above Long MAX_VALUE div 20`() {
        val largePayout = 5_000_000_000_000_000_000L
        val vaultCollateral = 8_000_000_000_000_000_000L

        val mergeEnv = RosenFactoryContractSpec().FactoryEnvironment()
        val vaultId = mergeEnv.vaultIdBytes().toHex()
        val mergeVault = mergeEnv.indexer.vaults.getValue(vaultId).box
        mergeEnv.indexer.vaults.getValue(vaultId).box = mergeVault.copy(
            tokens = mergeVault.tokens.withTokenAmount(1, vaultCollateral - largePayout),
            registers = mergeVault.registers + (8 to LongsValue(listOf(largePayout, 0L))),
        )
        val mergeDeal = mergeEnv.deal(status = 1).let { base ->
            base.copy(
                tokens = base.tokens.withTokenAmount(1, largePayout),
                registers = base.registers + (7 to LongsValue(base.longs(7).toMutableList().also { it[1] = largePayout })),
            )
        }
        mergeEnv.indexer.deals[mergeDeal.id] = TrackedDeal(mergeDeal)
        val source = mergeEnv.indexer.pools.getValue(mergeEnv.sourceIdHex).box
        val destination = mergeEnv.indexer.pools.getValue(mergeEnv.destinationId.toHex()).box
        val attestation = mergeEnv.indexer.pools.getValue(mergeEnv.attestationPoolIdBytes().toHex()).box

        val service = serviceMergeDistribution(mergeEnv.indexer.manifest, mergeDeal, source, destination, attestation)
        assertEquals(
            listOf(2_500_000_000_000_000L, 2_500_000_000_000_000L, 2_500_000_000_000_000L, 2_500_000_000_000_000L),
            service.map { it.amount },
        )
        assertEquals(10_000_000_000_000_000L, service.totalAmount)

        val digest = ByteArray(32) { 9 }
        val quorum = mergeEnv.quorum(RosenProtocol.paymentMessage(mergeEnv.destinationId, mergeDeal.bytes(4), 1, digest, 990))
        val mergeTx = RosenTransactionFactory.serviceMerge(mergeEnv.indexer, mergeDeal, mergeEnv.feeInput(), digest, 990, quorum, "large-merge", 1000)
        assertTrue(mergeEnv.verifyServiceMerge(mergeTx))
        assertTrue(mergeEnv.indexer.apply(mergeTx))

        val payoutEnv = RosenFactoryContractSpec().FactoryEnvironment()
        val payoutVault = payoutEnv.indexer.vaults.getValue(vaultId).box
        payoutEnv.indexer.vaults.getValue(vaultId).box = payoutVault.copy(
            tokens = payoutVault.tokens.withTokenAmount(1, vaultCollateral - largePayout),
            registers = payoutVault.registers + (8 to LongsValue(listOf(largePayout, 0L))),
        )
        val payoutDeal = payoutEnv.deal(status = 1).let { base ->
            base.copy(
                tokens = base.tokens.withTokenAmount(1, largePayout),
                registers = base.registers + (7 to LongsValue(base.longs(7).toMutableList().also { it[1] = largePayout })),
            )
        }
        payoutEnv.indexer.deals[payoutDeal.id] = TrackedDeal(payoutDeal)
        val payout = userPayoutDistribution(
            payoutEnv.indexer.manifest,
            payoutDeal,
            payoutEnv.indexer.pools.getValue(payoutEnv.sourceIdHex).box,
            payoutEnv.indexer.pools.getValue(payoutEnv.destinationId.toHex()).box,
            payoutEnv.indexer.pools.getValue(payoutEnv.attestationPoolIdBytes().toHex()).box,
        )
        assertEquals(
            listOf(10_000_000_000_000_000L, 10_000_000_000_000_000L, 2_500_000_000_000_000L, 5_000_000_000_000_000L, 4_972_500_000_000_000_000L),
            payout.map { it.amount },
        )
        assertEquals(largePayout, payout.totalAmount)

        val payoutTx = RosenTransactionFactory.userPayout(payoutEnv.indexer, payoutDeal, payoutEnv.feeInput(), "large-payout", 1101)
        assertTrue(payoutEnv.verifyAction(payoutEnv.payoutTree(), 2, payoutTx, byteVars = setOf(0, 1, 2, 3, 4, 5, 6)))
        assertTrue(payoutEnv.indexer.apply(payoutTx))

        // Verify near-MAX_VALUE payout and non-default UI fee bps without intermediate Long overflow.
        val nearMaxDeal = payoutDeal.copy(
            registers = payoutDeal.registers + (7 to LongsValue(payoutDeal.longs(7).toMutableList().also { it[1] = Long.MAX_VALUE - 7L })),
        )
        val highUiManifest = payoutEnv.indexer.manifest.copy(uiFeeBps = 50L)
        val nearMaxPayout = userPayoutDistribution(
            highUiManifest,
            nearMaxDeal,
            payoutEnv.indexer.pools.getValue(payoutEnv.sourceIdHex).box,
            payoutEnv.indexer.pools.getValue(payoutEnv.destinationId.toHex()).box,
            payoutEnv.indexer.pools.getValue(payoutEnv.attestationPoolIdBytes().toHex()).box,
        )
        assertTrue(nearMaxPayout.all { it.amount > 0L })
        assertEquals(Long.MAX_VALUE - 7L, nearMaxPayout.totalAmount)
    }
}
