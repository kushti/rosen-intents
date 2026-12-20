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
 * Deployment timing. Protocol delays are hardcoded in the contracts and must
 * match [RosenContractTiming]; only [withdrawalCommitGrace] remains a script
 * compiler parameter.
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
        require(sourceDisputeOpenDelay == RosenContractTiming.SOURCE_DISPUTE_OPEN_DELAY) {
            "sourceDisputeOpenDelay is hardcoded in the Rosen contracts at ${RosenContractTiming.SOURCE_DISPUTE_OPEN_DELAY}"
        }
        require(sourceTimeout == RosenContractTiming.SOURCE_TIMEOUT) {
            "sourceTimeout is hardcoded in the Rosen contracts at ${RosenContractTiming.SOURCE_TIMEOUT}"
        }
        require(serviceTimeout == RosenContractTiming.SERVICE_TIMEOUT) {
            "serviceTimeout is hardcoded in the Rosen contracts at ${RosenContractTiming.SERVICE_TIMEOUT}"
        }
        require(votingPeriod == RosenContractTiming.VOTING_PERIOD) {
            "votingPeriod is hardcoded in the Rosen contracts at ${RosenContractTiming.VOTING_PERIOD}"
        }
        require(reportMaxAge == RosenContractTiming.REPORT_MAX_AGE) {
            "reportMaxAge is hardcoded in the Rosen contracts at ${RosenContractTiming.REPORT_MAX_AGE}"
        }
        require(disputeBurnDelay == RosenContractTiming.DISPUTE_BURN_DELAY) {
            "disputeBurnDelay is hardcoded in the Rosen contracts at ${RosenContractTiming.DISPUTE_BURN_DELAY}"
        }
        require(withdrawalDelay == RosenContractTiming.WITHDRAWAL_DELAY) {
            "withdrawalDelay is fixed at ${RosenContractTiming.WITHDRAWAL_DELAY} and cannot be overridden by the manifest"
        }
        require(withdrawalCommitGrace > 0) { "withdrawalCommitGrace must be positive" }
    }

    /** Only constants still present as contract placeholders are emitted. */
    fun compilerConstants(): Map<String, ConstValue> = mapOf(
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(withdrawalCommitGrace),
    )

    companion object {
        val DEFAULT = RosenTiming()
        val FIVE_BLOCK_CANARY = RosenTiming(
            withdrawalCommitGrace = 5,
        )

        fun named(name: String?): RosenTiming = when (name?.trim()?.lowercase()) {
            null, "", "default", "production" -> DEFAULT
            "five-block", "five-block-canary", "test" -> FIVE_BLOCK_CANARY
            else -> throw IllegalArgumentException("unsupported Rosen timing profile $name")
        }
    }
}
