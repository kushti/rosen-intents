package p2pgate.rosen.offchain

import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.ContractParams
import p2pgate.contracts.SigmaBridge

/** Compiles a deployment's ErgoScript contract family and verifies its manifest script hashes. */
class RosenRuntimeContracts(
    private val manifest: DeploymentManifest,
    network: String,
    minPayoutAmount: Long = manifest.minimumPayoutAmount,
    checkVaultScriptHash: Boolean = true,
    checkSourceReportScriptHash: Boolean = true,
) {
    private val prefix = when (network.lowercase()) {
        "mainnet" -> ContractParams.NETWORK_PREFIX_MAINNET
        "testnet" -> ContractParams.NETWORK_PREFIX_TESTNET
        else -> throw IllegalArgumentException("unsupported network $network")
    }
    private val timingConstants = manifest.timing.compilerConstants()
    private val actionConstants = mapOf(
        "SOURCE_REPORT_ACTION_NFT" to bytes(manifest.sourceReportActionNft),
        "OPEN_DISPUTE_ACTION_NFT" to bytes(manifest.openDisputeActionNft),
        "NO_DEAL_MERGE_ACTION_NFT" to bytes(manifest.noDealMergeActionNft),
        "SERVICE_MERGE_ACTION_NFT" to bytes(manifest.serviceMergeActionNft),
        "USER_PAYOUT_ACTION_NFT" to bytes(manifest.userPayoutActionNft),
    )
    val dealTree = ContractCompiler.compileResourceV6("rosen_deal.es", actionConstants, prefix)
    val disputeTree = ContractCompiler.compileResourceV6("rosen_dispute.es", actionConstants + timingConstants, prefix)
    val permitTree = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "DISSOLVE_ACTION_NFT" to bytes(manifest.dissolveActionNft),
    ), prefix)
    val admitOperatorTree = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
        "PERMIT_SCRIPT_HASH" to bytes(hash(permitTree)),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(manifest.permitMinNanoErg),
        "ADMIT_OPERATOR_ACTION_NFT" to bytes(manifest.admitOperatorActionNft),
    ), prefix)
    val poolTree = ContractCompiler.compileResourceV6("rosen_pool.es", actionConstants + timingConstants + mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "PERMIT_SCRIPT_HASH" to bytes(hash(permitTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(manifest.permitMinNanoErg),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
        "ADMIT_OPERATOR_ACTION_NFT" to bytes(manifest.admitOperatorActionNft),
        "DISSOLVE_ACTION_NFT" to bytes(manifest.dissolveActionNft),
    ), prefix)
    val dissolveActionTree = ContractCompiler.compileResourceV6("rosen_pool_dissolve.es", mapOf(
        "DISSOLVE_ACTION_NFT" to bytes(manifest.dissolveActionNft),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "PERMIT_SCRIPT_HASH" to bytes(hash(permitTree)),
    ) + timingConstants, prefix)
    private val settlementActionConstants = actionConstants + timingConstants + mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
        "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
    )
    val sourceReportTree = ContractCompiler.compileResourceV6("rosen_deal_source_report.es", settlementActionConstants, prefix)
    val serviceMergeTree = ContractCompiler.compileResourceV6("rosen_deal_service_merge.es", settlementActionConstants, prefix)
    val noDealMergeTree = ContractCompiler.compileResourceV6("rosen_deal_no_deal_merge.es", settlementActionConstants, prefix)
    val userPayoutTree = ContractCompiler.compileResourceV6("rosen_deal_user_payout.es", settlementActionConstants, prefix)
    val openDisputeTree = ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", actionConstants + timingConstants + mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
    ), prefix)
    val vaultTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(manifest.dealMinNanoErg),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(manifest.settlementReserve),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(manifest.vaultMinNanoErg),
        "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("${minPayoutAmount}L"),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(manifest.uiRecipientHash),
    ) + manifest.timing.compilerConstants(), prefix)

    init {
        require(manifest.dealScriptHash == hash(dealTree)) { "deal script hash mismatch: expected ${manifest.dealScriptHash}, got ${hash(dealTree)}" }
        require(manifest.disputeScriptHash == hash(disputeTree)) { "dispute script hash mismatch" }
        require(manifest.permitScriptHash == hash(permitTree)) { "permit script hash mismatch" }
        require(manifest.poolScriptHash == hash(poolTree)) { "pool script hash mismatch" }
        if (checkVaultScriptHash) require(manifest.vaultScriptHash == hash(vaultTree)) { "vault script hash mismatch" }
        require(manifest.actionScripts[manifest.admitOperatorActionNft] == hash(admitOperatorTree)) { "AdmitOperator script hash mismatch" }
        if (checkSourceReportScriptHash) require(manifest.actionScripts[manifest.sourceReportActionNft] == hash(sourceReportTree)) { "SourceReport script hash mismatch" }
        require(manifest.actionScripts[manifest.serviceMergeActionNft] == hash(serviceMergeTree)) { "ServiceMerge script hash mismatch" }
        require(manifest.actionScripts[manifest.noDealMergeActionNft] == hash(noDealMergeTree)) { "NoDealMerge script hash mismatch" }
        require(manifest.actionScripts[manifest.userPayoutActionNft] == hash(userPayoutTree)) { "UserPayout script hash mismatch" }
        require(manifest.actionScripts[manifest.openDisputeActionNft] == hash(openDisputeTree)) { "OpenDispute script hash mismatch" }
        require(manifest.actionScripts[manifest.dissolveActionNft] == hash(dissolveActionTree)) { "Dissolve action script hash mismatch" }
    }

    fun trees(additionalTrees: Map<String, sigma.ast.ErgoTree> = emptyMap()): Map<String, sigma.ast.ErgoTree> = mapOf(
        manifest.dealScriptHash to dealTree,
        manifest.disputeScriptHash to disputeTree,
        manifest.permitScriptHash to permitTree,
        manifest.poolScriptHash to poolTree,
        manifest.vaultScriptHash to vaultTree,
        manifest.actionScripts.getValue(manifest.admitOperatorActionNft) to admitOperatorTree,
        manifest.actionScripts.getValue(manifest.sourceReportActionNft) to sourceReportTree,
        manifest.actionScripts.getValue(manifest.serviceMergeActionNft) to serviceMergeTree,
        manifest.actionScripts.getValue(manifest.noDealMergeActionNft) to noDealMergeTree,
        manifest.actionScripts.getValue(manifest.userPayoutActionNft) to userPayoutTree,
        manifest.actionScripts.getValue(manifest.openDisputeActionNft) to openDisputeTree,
        manifest.actionScripts.getValue(manifest.dissolveActionNft) to dissolveActionTree,
    ) + additionalTrees

    fun adapter(
        additionalTrees: Map<String, sigma.ast.ErgoTree> = emptyMap(),
        additionalPoolScriptHashes: Set<String> = emptySet(),
    ): RosenAppkitAdapter = RosenAppkitAdapter(
        trees = trees(additionalTrees),
        avlTrees = emptyMap(),
        groups = emptyMap(),
        avlTreeResolver = { scriptHash, encoded ->
            if (scriptHash == manifest.poolScriptHash || scriptHash in additionalPoolScriptHashes) SigmaBridge.avlTreeFromDigest(encoded, 40, 32)
            else sigma.data.CAvlTree(sigma.data.AvlTreeData(SigmaBridge.collFrom(encoded), sigma.data.AvlTreeFlags.InsertOnly(), 8, scala.Option.empty()))
        },
        groupResolver = SigmaBridge::groupElement,
    )

    private fun hash(tree: sigma.ast.ErgoTree): String = SigmaBridge.blake2b256(tree.bytes()).toHex()
    private fun bytes(hex: String) = ConstValue.Bytes(hex.hexToBytes())
}
