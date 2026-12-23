package p2pgate.rosen.offchain

import p2pgate.contracts.ConstValue
import kotlinx.serialization.Serializable

/** Block timing hardcoded by the current Rosen ErgoScript contracts. */
object RosenContractTiming {
    const val SOURCE_DISPUTE_OPEN_DELAY = 120L
    const val SOURCE_TIMEOUT = 360L
    const val SERVICE_TIMEOUT = 180L
    const val VOTING_PERIOD = 180L
    const val REPORT_MAX_AGE = 30L
    const val DISPUTE_BURN_DELAY = 788_400L
    const val WITHDRAWAL_DELAY = 5_040L
    const val WITHDRAWAL_COMMIT_GRACE = 720L
}

/**
 * Deployment timing. Defaults preserve the canonical Rosen contracts. Explicit
 * profiles may select different values, which intentionally changes script hashes.
 */
@Serializable
data class RosenTiming(
    val sourceDisputeOpenDelay: Long = RosenContractTiming.SOURCE_DISPUTE_OPEN_DELAY,
    val sourceTimeout: Long = RosenContractTiming.SOURCE_TIMEOUT,
    val serviceTimeout: Long = RosenContractTiming.SERVICE_TIMEOUT,
    val votingPeriod: Long = RosenContractTiming.VOTING_PERIOD,
    val reportMaxAge: Long = RosenContractTiming.REPORT_MAX_AGE,
    val disputeBurnDelay: Long = RosenContractTiming.DISPUTE_BURN_DELAY,
    val withdrawalDelay: Long = RosenContractTiming.WITHDRAWAL_DELAY,
    val withdrawalCommitGrace: Long = RosenContractTiming.WITHDRAWAL_COMMIT_GRACE,
) {
    init {
        require(sourceDisputeOpenDelay > 0 && sourceTimeout >= sourceDisputeOpenDelay) { "invalid source dispute timing" }
        require(serviceTimeout > 0 && votingPeriod > 0 && reportMaxAge > 0) { "protocol timeouts must be positive" }
        require(disputeBurnDelay > 0 && withdrawalDelay > 0 && withdrawalCommitGrace > 0) { "withdrawal and dispute delays must be positive" }
    }

    fun compilerConstants(): Map<String, ConstValue> = mapOf(
        "SOURCE_DISPUTE_OPEN_DELAY" to ConstValue.LongNum(sourceDisputeOpenDelay),
        "SOURCE_TIMEOUT" to ConstValue.LongNum(sourceTimeout),
        "SERVICE_TIMEOUT" to ConstValue.LongNum(serviceTimeout),
        "VOTING_PERIOD" to ConstValue.LongNum(votingPeriod),
        "REPORT_MAX_AGE" to ConstValue.LongNum(reportMaxAge),
        "DISPUTE_BURN_DELAY" to ConstValue.LongNum(disputeBurnDelay),
        "WITHDRAWAL_DELAY" to ConstValue.LongNum(withdrawalDelay),
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(withdrawalCommitGrace),
    )

    companion object {
        val DEFAULT = RosenTiming()
        val FIVE_BLOCK_CANARY = RosenTiming(
            withdrawalCommitGrace = 5,
        )
        val FIVE_BLOCK_PROTOCOL_CANARY = RosenTiming(
            sourceDisputeOpenDelay = 5,
            sourceTimeout = 5,
            serviceTimeout = 5,
            votingPeriod = 5,
            reportMaxAge = 5,
            disputeBurnDelay = 5,
            withdrawalDelay = 5,
            withdrawalCommitGrace = 5,
        )

        fun named(name: String?): RosenTiming = when (name?.trim()?.lowercase()) {
            null, "", "default", "production" -> DEFAULT
            "five-block", "five-block-canary", "test" -> FIVE_BLOCK_CANARY
            "five-block-protocol", "five-block-all", "test-five-block" -> FIVE_BLOCK_PROTOCOL_CANARY
            else -> throw IllegalArgumentException("unsupported Rosen timing profile $name")
        }
    }
}
