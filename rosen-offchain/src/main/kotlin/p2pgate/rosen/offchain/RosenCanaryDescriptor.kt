package p2pgate.rosen.offchain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RosenEvidenceMode {
    @SerialName("synthetic") SYNTHETIC,
    @SerialName("real") REAL,
}

/** Mainnet canary deployment parameters with validation and cost-cap reporting. */
@Serializable
data class RosenCanaryDescriptor(
    val network: String,
    val activatedVersion: Int,
    val ergoTreeVersion: Int,
    val deploymentId: String,
    val dealCount: Int = 4,
    val evidenceMode: RosenEvidenceMode = RosenEvidenceMode.REAL,
    val fundingAddress: String,
    val manifest: DeploymentManifestDto,
    val pools: List<RosenPoolDeployment>,
    val vault: RosenVaultDeployment,
    val caps: RosenCanaryCaps,
) {
    fun validate(): RosenCostReport {
        require(network == "mainnet") { "canary network must be mainnet" }
        require(activatedVersion == 3) { "V6 contracts require activated version 3" }
        require(ergoTreeVersion == 3) { "V6 contracts require ErgoTree version 3" }
        require(dealCount in 1..4) { "dealCount must be in 1..4" }
        deploymentId.requireHex(32, "deploymentId")
        require(fundingAddress.isNotBlank()) { "fundingAddress is required" }
        require(pools.size == 2) { "canary requires source/attestation and destination pools" }
        require(pools.map { it.poolNftId }.toSet().size == 2) { "pool NFT ids must differ" }
        pools.forEachIndexed { index, pool ->
            pool.poolNftId.requireHex(32, "pools[$index].poolNftId")
            pool.disputeTokenId.requireHex(32, "pools[$index].disputeTokenId")
            pool.operatorTokenId.requireHex(32, "pools[$index].operatorTokenId")
            pool.feeRecipientHash.requireHex(32, "pools[$index].feeRecipientHash")
            require(pool.poolNftId != pool.disputeTokenId && pool.poolNftId != pool.operatorTokenId && pool.disputeTokenId != pool.operatorTokenId)
        }
        vault.vaultNftId.requireHex(32, "vault.vaultNftId")
        vault.collateralTokenId.requireHex(32, "vault.collateralTokenId")
        vault.dealTokenId.requireHex(32, "vault.dealTokenId")
        vault.ownerPublicKey.requireHex(33, "vault.ownerPublicKey")
        vault.backupRecipientHash.requireHex(32, "vault.backupRecipientHash")
        require(vault.collateralAmount > 0) { "collateral amount must be positive" }
        require(vault.maxDeals >= 6) { "at least six deal tokens are required for the canary" }
        require(vault.attestationPoolNftId == pools[0].poolNftId) { "vault attestation pool must be Pool A" }
        val minimumVaultValue = manifest.vaultMinNanoErg + manifest.dealMinNanoErg + manifest.settlementReserve + 2 * manifest.disputeMinNanoErg
        require(vault.valueNanoErg >= minimumVaultValue) { "vault value must be at least $minimumVaultValue nanoERG" }
        manifest.validate()
        val report = costReport()
        require(report.minerFeesNanoErg <= caps.maxMinerFeesNanoErg) { "miner fees exceed cap" }
        require(report.lockedStakeNanoErg <= caps.maxLockedStakeNanoErg) { "locked ERG stake exceeds cap" }
        require(vault.valueNanoErg <= caps.maxSealedVaultNanoErg) { "sealed vault value exceeds cap" }
        if (evidenceMode == RosenEvidenceMode.REAL) {
            require(caps.maxSourcePiconero.toULong() > 0uL && caps.maxDestinationPiconero.toULong() > 0uL) { "Monero caps must be positive for real evidence" }
        }
        return report
    }

    fun costReport(): RosenCostReport {
        val transactionCount = 35 + listOf(3, 13, 17, 22)[dealCount - 1]
        return RosenCostReport(
            dealCount = dealCount,
            evidenceMode = evidenceMode,
            transactionCount = transactionCount,
            minerFeesNanoErg = Math.multiplyExact(transactionCount.toLong(), 1_000_000L),
            lockedStakeNanoErg = Math.multiplyExact(16L, manifest.permitMinNanoErg + manifest.operatorErgStake),
            lockedRsnAmount = Math.multiplyExact(16L, manifest.operatorRsnStake),
            sealedVaultNanoErg = vault.valueNanoErg,
            sealedCollateralAmount = vault.collateralAmount,
        )
    }

    fun deploymentManifest(): DeploymentManifest = manifest.toModel(deploymentId.hexToBytes())
}

@Serializable
data class RosenPoolDeployment(
    val poolNftId: String,
    val disputeTokenId: String,
    val operatorTokenId: String,
    val feeRecipientHash: String,
)

@Serializable
data class RosenVaultDeployment(
    val vaultNftId: String,
    val collateralTokenId: String,
    val dealTokenId: String,
    val collateralAmount: Long,
    val maxDeals: Long,
    val valueNanoErg: Long,
    val ownerPublicKey: String,
    val backupRecipientHash: String,
    val attestationPoolNftId: String,
)

@Serializable
data class RosenCanaryCaps(
    val maxMinerFeesNanoErg: Long,
    val maxLockedStakeNanoErg: Long,
    val maxSealedVaultNanoErg: Long,
    val maxSourcePiconero: String,
    val maxDestinationPiconero: String,
)

@Serializable
data class RosenCostReport(
    val dealCount: Int,
    val evidenceMode: RosenEvidenceMode,
    val transactionCount: Int,
    val minerFeesNanoErg: Long,
    val lockedStakeNanoErg: Long,
    val lockedRsnAmount: Long,
    val sealedVaultNanoErg: Long,
    val sealedCollateralAmount: Long,
)

@Serializable
data class DeploymentManifestDto(
    val poolScriptHash: String,
    val vaultScriptHash: String,
    val dealScriptHash: String,
    val disputeScriptHash: String,
    val permitScriptHash: String,
    val actionScripts: Map<String, String>,
    val admitOperatorActionNft: String,
    val sourceReportActionNft: String,
    val openDisputeActionNft: String,
    val serviceMergeActionNft: String,
    val noDealMergeActionNft: String,
    val userPayoutActionNft: String,
    val dissolveActionNft: String,
    val initialDisputeTokens: Long = 100_000_000,
    val initialOperatorTokens: Long = 8,
    val operatorRsnStake: Long,
    val operatorErgStake: Long,
    val rsnTokenId: String,
    val emptyTree: String,
    val dealMinNanoErg: Long,
    val disputeMinNanoErg: Long,
    val settlementReserve: Long,
    val vaultMinNanoErg: Long,
    val trackerMinNanoErg: Long,
    val permitMinNanoErg: Long,
    val uiRecipientHash: String,
    val feeOutputNanoErg: Long = 1_000_000,
    val uiFeeBps: Long = 5,
    val timing: RosenTiming = RosenTiming.DEFAULT,
) {
    fun validate() {
        poolScriptHash.requireHex(32, "poolScriptHash")
        vaultScriptHash.requireHex(32, "vaultScriptHash")
        dealScriptHash.requireHex(32, "dealScriptHash")
        disputeScriptHash.requireHex(32, "disputeScriptHash")
        permitScriptHash.requireHex(32, "permitScriptHash")
        actionScripts.forEach { (nft, hash) ->
            nft.requireHex(32, "action NFT id")
            hash.requireHex(32, "action script hash")
        }
        val actionIds = listOf(
            admitOperatorActionNft, sourceReportActionNft, openDisputeActionNft,
            serviceMergeActionNft, noDealMergeActionNft, userPayoutActionNft, dissolveActionNft,
        )
        actionIds.forEach { it.requireHex(32, "action NFT id") }
        require(actionIds.toSet().size == actionIds.size) { "action NFT ids must be unique" }
        require(actionScripts.keys == actionIds.toSet()) { "actionScripts must cover every action NFT" }
        require(initialDisputeTokens > 0 && initialOperatorTokens == 8L) { "invalid pool token supplies" }
        require(operatorRsnStake > 0 && operatorErgStake >= 0) { "invalid operator stake" }
        rsnTokenId.requireHex(32, "rsnTokenId")
        emptyTree.requireHex(33, "emptyTree")
        require(dealMinNanoErg > 0 && disputeMinNanoErg > 0 && settlementReserve == 5 * feeOutputNanoErg)
        require(vaultMinNanoErg > 0 && trackerMinNanoErg > 0 && permitMinNanoErg > 0 && feeOutputNanoErg > 0)
        require(uiFeeBps > 0) { "UI fee must be positive" }
        uiRecipientHash.requireHex(32, "uiRecipientHash")
    }

    fun toModel(deploymentId: ByteArray): DeploymentManifest = DeploymentManifest(
        deploymentId = deploymentId,
        poolScriptHash = poolScriptHash,
        vaultScriptHash = vaultScriptHash,
        dealScriptHash = dealScriptHash,
        disputeScriptHash = disputeScriptHash,
        permitScriptHash = permitScriptHash,
        actionScripts = actionScripts,
        admitOperatorActionNft = admitOperatorActionNft,
        sourceReportActionNft = sourceReportActionNft,
        openDisputeActionNft = openDisputeActionNft,
        serviceMergeActionNft = serviceMergeActionNft,
        noDealMergeActionNft = noDealMergeActionNft,
        userPayoutActionNft = userPayoutActionNft,
        dissolveActionNft = dissolveActionNft,
        initialDisputeTokens = initialDisputeTokens,
        initialOperatorTokens = initialOperatorTokens,
        operatorRsnStake = operatorRsnStake,
        operatorErgStake = operatorErgStake,
        rsnTokenId = rsnTokenId,
        emptyTree = emptyTree.hexToBytes(),
        dealMinNanoErg = dealMinNanoErg,
        disputeMinNanoErg = disputeMinNanoErg,
        settlementReserve = settlementReserve,
        vaultMinNanoErg = vaultMinNanoErg,
        trackerMinNanoErg = trackerMinNanoErg,
        permitMinNanoErg = permitMinNanoErg,
        uiRecipientHash = uiRecipientHash.hexToBytes(),
        feeOutputNanoErg = feeOutputNanoErg,
        uiFeeBps = uiFeeBps,
        timing = timing,
    )
}

private fun String.requireHex(bytes: Int, field: String) {
    require(length == bytes * 2) { "$field must contain $bytes bytes" }
    runCatching { hexToBytes() }.getOrElse { throw IllegalArgumentException("$field must be lowercase hex", it) }
}
