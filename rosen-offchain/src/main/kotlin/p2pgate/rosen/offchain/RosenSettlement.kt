package p2pgate.rosen.offchain

import java.math.BigInteger

private val BPS_DENOMINATOR = BigInteger.valueOf(10_000L)
private val FIVE_BPS = BigInteger.valueOf(5L)
private val TWENTY_BPS = BigInteger.valueOf(20L)

private fun bpsFee(payout: Long, bps: BigInteger): Long =
    BigInteger.valueOf(payout).multiply(bps).divide(BPS_DENOMINATOR).longValueExact()

internal data class SettlementPayment(val recipient: ByteArray, val amount: Long)

internal val List<SettlementPayment>.totalAmount: Long get() = fold(0L) { acc, payment -> Math.addExact(acc, payment.amount) }

internal fun serviceMergeDistribution(
    manifest: DeploymentManifest,
    deal: RosenBox,
    source: RosenBox,
    destination: RosenBox,
    attestation: RosenBox,
): List<SettlementPayment> {
    val payout = deal.longs(7)[1]
    val poolFee = bpsFee(payout, FIVE_BPS)
    val uiFee = bpsFee(payout, BigInteger.valueOf(manifest.uiFeeBps))
    val recipients = listOf(source.bytes(7), destination.bytes(7), attestation.bytes(7), deal.byteLists(6)[4])
    val amounts = listOf(poolFee, poolFee, poolFee, uiFee)
    return recipients.mapIndexed { index, recipient -> SettlementPayment(recipient, amounts[index]) }
}

internal fun userPayoutDistribution(
    manifest: DeploymentManifest,
    deal: RosenBox,
    source: RosenBox,
    destination: RosenBox,
    attestation: RosenBox,
): List<SettlementPayment> {
    val payout = deal.longs(7)[1]
    val poolFee = bpsFee(payout, TWENTY_BPS)
    val attestationFee = bpsFee(payout, FIVE_BPS)
    val uiFee = bpsFee(payout, BigInteger.valueOf(manifest.uiFeeBps).shiftLeft(1))
    val recipients = listOf(source.bytes(7), destination.bytes(7), attestation.bytes(7), deal.byteLists(6)[4], deal.bytes(5))
    val amounts = listOf(poolFee, poolFee, attestationFee, uiFee, payout - 2 * poolFee - attestationFee - uiFee)
    return recipients.mapIndexed { index, recipient -> SettlementPayment(recipient, amounts[index]) }
}

internal fun List<SettlementPayment>.matches(outputs: List<RosenBox>, assetId: String, feeOutputNanoErg: Long): Boolean =
    outputs.size == size && indices.all { index ->
        outputs[index].value == feeOutputNanoErg && outputs[index].scriptHash == this[index].recipient.toHex() &&
            outputs[index].tokens == listOf(RosenToken(assetId, this[index].amount))
    }

internal fun List<SettlementPayment>.toOutputs(
    transactionId: String,
    height: Int,
    assetId: String,
    feeOutputNanoErg: Long,
): List<RosenBox> = mapIndexed { index, payment ->
    RosenBox(
        "$transactionId:${index + 1}", payment.recipient.toHex(), feeOutputNanoErg, height,
        listOf(RosenToken(assetId, payment.amount)), emptyMap(),
    )
}
