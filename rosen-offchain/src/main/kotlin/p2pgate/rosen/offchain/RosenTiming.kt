package p2pgate.rosen.offchain

import p2pgate.contracts.ConstValue
import kotlinx.serialization.Serializable

@Serializable
data class RosenTiming(
    val sourceDisputeOpenDelay: Long = 120,
    val sourceTimeout: Long = 360,
    val serviceTimeout: Long = 180,
    val votingPeriod: Long = 180,
    val reportMaxAge: Long = 30,
    val disputeBurnDelay: Long = 788_400,
    val withdrawalDelay: Long = 5_040,
    val withdrawalCommitGrace: Long = 720,
) {
    init {
        val values = listOf(
            sourceDisputeOpenDelay, sourceTimeout, serviceTimeout, votingPeriod,
            reportMaxAge, disputeBurnDelay, withdrawalDelay, withdrawalCommitGrace,
        )
        require(values.all { it > 0 }) { "timing values must be positive" }
        require(sourceDisputeOpenDelay <= sourceTimeout) { "source dispute opening delay exceeds source timeout" }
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
            sourceDisputeOpenDelay = 5,
            sourceTimeout = 5,
            serviceTimeout = 5,
            votingPeriod = 180,
            reportMaxAge = 5,
            disputeBurnDelay = 5,
            withdrawalDelay = 5,
            withdrawalCommitGrace = 5,
        )

        fun named(name: String?): RosenTiming = when (name?.trim()?.lowercase()) {
            null, "", "default", "production" -> DEFAULT
            "five-block", "five-block-canary", "test" -> FIVE_BLOCK_CANARY
            else -> throw IllegalArgumentException("unsupported Rosen timing profile $name")
        }
    }
}
