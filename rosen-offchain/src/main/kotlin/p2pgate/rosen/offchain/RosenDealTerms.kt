package p2pgate.rosen.offchain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import p2pgate.dealprotocol.Blake2b256

/** Canonical chain-binding terms for a Rosen swap, including its deterministic deal identifier. */
class RosenDealTerms(
    val vaultId: ByteArray,
    val nonce: Long,
    val sourceChain: Int,
    val sourceAsset: ByteArray,
    val sourceAddress: ByteArray,
    val serviceDepositAddress: ByteArray,
    val backupRecipientHash: ByteArray,
    val sourceAmount: Long,
    val destinationChain: Int,
    val destinationAsset: ByteArray,
    val receivingAddress: ByteArray,
    val minimumReceiveAmount: Long,
    val signedAt: Long,
    val sourcePoolId: ByteArray,
    val destinationPoolId: ByteArray,
    val payoutAmount: Long,
    val maxDisputeNanoErg: Long,
    val minimumPayoutAmount: Long = MIN_PAYOUT_AMOUNT,
) {
    val version: Int = VERSION
    val dealId: ByteArray get() = RosenProtocol.dealId(encode())

    fun encode(): ByteArray {
        validate()
        val out = ByteArrayOutputStream(encodedSize())
        out.write(VERSION)
        out.write(vaultId)
        out.write(longBytes(nonce))
        out.write(intBytes(sourceChain))
        out.write(sourceAsset)
        out.variable(sourceAddress)
        out.variable(serviceDepositAddress)
        out.write(backupRecipientHash)
        out.write(longBytes(sourceAmount))
        out.write(intBytes(destinationChain))
        out.write(destinationAsset)
        out.variable(receivingAddress)
        out.write(longBytes(minimumReceiveAmount))
        out.write(longBytes(signedAt))
        out.write(sourcePoolId)
        out.write(destinationPoolId)
        out.write(longBytes(payoutAmount))
        out.write(longBytes(maxDisputeNanoErg))
        return out.toByteArray()
    }

    fun encodedSize(): Int = FIXED_SIZE + sourceAddress.size + serviceDepositAddress.size + receivingAddress.size

    fun validatePolicy(disputeMinNanoErg: Long) {
        require(disputeMinNanoErg >= 0 && disputeMinNanoErg <= Long.MAX_VALUE / 2) { "dispute minimum is out of range" }
        require(maxDisputeNanoErg >= 2 * disputeMinNanoErg) { "maxDisputeNanoErg is below twice the deployment minimum" }
    }

    private fun validate() {
        vaultId.requireSize(32, "vaultId")
        sourceAsset.requireSize(32, "sourceAsset")
        backupRecipientHash.requireSize(32, "backupRecipientHash")
        destinationAsset.requireSize(32, "destinationAsset")
        sourcePoolId.requireSize(32, "sourcePoolId")
        destinationPoolId.requireSize(32, "destinationPoolId")
        require(sourceAddress.size in 1..256) { "sourceAddress length must be in 1..256" }
        require(serviceDepositAddress.size in 1..256) { "serviceDepositAddress length must be in 1..256" }
        require(receivingAddress.size in 1..256) { "receivingAddress length must be in 1..256" }
        require(sourceChain >= 0 && destinationChain >= 0) { "chain ids must be non-negative" }
        require(nonce >= 0) { "nonce must be non-negative" }
        require(sourceAmount > 0 && minimumReceiveAmount > 0) { "amounts must be positive" }
        require(signedAt >= 0) { "signedAt must be non-negative" }
        require(minimumPayoutAmount > 0) { "minimumPayoutAmount must be positive" }
        require(payoutAmount >= minimumPayoutAmount) { "payoutAmount is below $minimumPayoutAmount" }
        require(maxDisputeNanoErg >= 0) { "maxDisputeNanoErg must be non-negative" }
    }

    override fun equals(other: Any?): Boolean = other is RosenDealTerms && encode().contentEquals(other.encode())
    override fun hashCode(): Int = encode().contentHashCode()
    override fun toString(): String = "RosenDealTerms(dealId=${dealId.toHex()}, vaultId=${vaultId.toHex()}, nonce=$nonce)"

    companion object {
        const val VERSION = 1
        const val MIN_PAYOUT_AMOUNT = 10_000L
        private const val FIXED_SIZE = 255

        fun decode(bytes: ByteArray, disputeMinNanoErg: Long, minimumPayoutAmount: Long = MIN_PAYOUT_AMOUNT): RosenDealTerms {
            require(bytes.size >= FIXED_SIZE + 3) { "deal terms are too short" }
            require(bytes[0].toInt() == VERSION) { "unsupported deal terms version ${bytes[0]}" }
            var offset = 1
            fun take(size: Int): ByteArray {
                require(offset + size <= bytes.size) { "truncated deal terms" }
                return bytes.copyOfRange(offset, offset + size).also { offset += size }
            }
            fun i16(): Int {
                val value = ByteBuffer.wrap(take(2)).short.toInt()
                require(value >= 0) { "negative address length" }
                return value
            }
            fun i32(): Int = ByteBuffer.wrap(take(4)).int
            fun i64(): Long = ByteBuffer.wrap(take(8)).long
            fun variable(): ByteArray = take(i16())

            val terms = RosenDealTerms(
                vaultId = take(32),
                nonce = i64(),
                sourceChain = i32(),
                sourceAsset = take(32),
                sourceAddress = variable(),
                serviceDepositAddress = variable(),
                backupRecipientHash = take(32),
                sourceAmount = i64(),
                destinationChain = i32(),
                destinationAsset = take(32),
                receivingAddress = variable(),
                minimumReceiveAmount = i64(),
                signedAt = i64(),
                sourcePoolId = take(32),
                destinationPoolId = take(32),
                payoutAmount = i64(),
                maxDisputeNanoErg = i64(),
                minimumPayoutAmount = minimumPayoutAmount,
            )
            require(offset == bytes.size) { "trailing bytes after deal terms" }
            require(terms.encode().contentEquals(bytes)) { "non-canonical deal terms" }
            terms.validatePolicy(disputeMinNanoErg)
            return terms
        }

        private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
        private fun ByteArrayOutputStream.variable(value: ByteArray) {
            write(ByteBuffer.allocate(2).putShort(value.size.toShort()).array())
            write(value)
        }
    }
}

/** Defines domain-separated identifiers and signed messages used by the Rosen protocol. */
object RosenProtocol {
    val DEAL_DOMAIN = "RID1".encodeToByteArray()
    val SERVICE_DOMAIN = "RIS1".encodeToByteArray()
    val ATTEST_DOMAIN = "RIA1".encodeToByteArray()
    val PAYMENT_DOMAIN = "RIP1".encodeToByteArray()
    val DISSOLVE_DOMAIN = "RPD1".encodeToByteArray()

    fun dealId(encodedTerms: ByteArray): ByteArray = Blake2b256.digest(DEAL_DOMAIN, encodedTerms)
    fun serviceMessage(encodedTerms: ByteArray): ByteArray = SERVICE_DOMAIN + encodedTerms
    fun preDealMessage(attestationPoolId: ByteArray, dealId: ByteArray): ByteArray =
        ATTEST_DOMAIN + attestationPoolId.requireSize(32, "attestationPoolId") + dealId.requireSize(32, "dealId")
    fun dissolveMessage(poolNftId: ByteArray, trackerBoxId: ByteArray): ByteArray =
        DISSOLVE_DOMAIN + poolNftId.requireSize(32, "poolNftId") + trackerBoxId.requireSize(32, "trackerBoxId")

    fun paymentMessage(
        paymentPoolId: ByteArray,
        dealId: ByteArray,
        reportKind: Int,
        eventDigest: ByteArray,
        reportHeight: Long,
    ): ByteArray {
        require(reportKind == 0 || reportKind == 1) { "reportKind must be 0 or 1" }
        return PAYMENT_DOMAIN + paymentPoolId.requireSize(32, "paymentPoolId") +
            dealId.requireSize(32, "dealId") + byteArrayOf(reportKind.toByte()) +
            eventDigest.requireSize(32, "eventDigest") + longBytes(reportHeight)
    }
}
