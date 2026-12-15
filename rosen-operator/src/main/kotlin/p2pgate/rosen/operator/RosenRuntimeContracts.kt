package p2pgate.rosen.operator

import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.ContractParams
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

class RosenRuntimeContracts(private val manifest: DeploymentManifest, network: String) {
    private val prefix = when (network.lowercase()) {
        "mainnet" -> ContractParams.NETWORK_PREFIX_MAINNET
        "testnet" -> ContractParams.NETWORK_PREFIX_TESTNET
        else -> throw IllegalArgumentException("unsupported network $network")
    }
    private val actionConstants = mapOf(
        "SOURCE_REPORT_ACTION_NFT" to bytes(manifest.sourceReportActionNft),
        "OPEN_DISPUTE_ACTION_NFT" to bytes(manifest.openDisputeActionNft),
        "NO_DEAL_MERGE_ACTION_NFT" to bytes(manifest.noDealMergeActionNft),
        "SERVICE_MERGE_ACTION_NFT" to bytes(manifest.serviceMergeActionNft),
        "USER_PAYOUT_ACTION_NFT" to bytes(manifest.userPayoutActionNft),
    )
    val dealTree = ContractCompiler.compileResourceV6("rosen_deal.es", actionConstants, prefix)
    val disputeTree = ContractCompiler.compileResourceV6("rosen_dispute.es", actionConstants, prefix)
    val permitTree = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
    ), prefix)
    val poolTree = ContractCompiler.compileResourceV6("rosen_pool.es", actionConstants + mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "PERMIT_SCRIPT_HASH" to bytes(hash(permitTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(manifest.permitMinNanoErg),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
        "ADMIT_OPERATOR_ACTION_NFT" to bytes(manifest.admitOperatorActionNft),
        "TOP_UP_ACTION_NFT" to bytes(manifest.topUpActionNft),
    ), prefix)
    val openDisputeTree = ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
    ), prefix)
    val topUpTree = ContractCompiler.compileResourceV6("rosen_pool_top_up.es", emptyMap(), prefix)
    val vaultTree = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to bytes(hash(dealTree)),
        "DISPUTE_SCRIPT_HASH" to bytes(hash(disputeTree)),
        "TRACKER_SCRIPT_HASH" to bytes(hash(poolTree)),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(manifest.dealMinNanoErg),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(manifest.settlementReserve),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(manifest.vaultMinNanoErg),
        "WITHDRAWAL_DELAY" to ConstValue.Raw("5040L"),
        "WITHDRAWAL_COMMIT_GRACE" to ConstValue.LongNum(720L),
        "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(manifest.uiRecipientHash),
    ), prefix)

    init {
        require(manifest.dealScriptHash == hash(dealTree)) { "deal script hash mismatch" }
        require(manifest.disputeScriptHash == hash(disputeTree)) { "dispute script hash mismatch" }
        require(manifest.permitScriptHash == hash(permitTree)) { "permit script hash mismatch" }
        require(manifest.poolScriptHash == hash(poolTree)) { "pool script hash mismatch" }
        require(manifest.vaultScriptHash == hash(vaultTree)) { "vault script hash mismatch" }
        require(manifest.actionScripts[manifest.openDisputeActionNft] == hash(openDisputeTree)) { "OpenDispute script hash mismatch" }
        require(manifest.actionScripts[manifest.topUpActionNft] == hash(topUpTree)) { "TopUp script hash mismatch" }
    }

    fun adapter(additionalTrees: Map<String, sigma.ast.ErgoTree> = emptyMap()): RosenAppkitAdapter = RosenAppkitAdapter(
        trees = mapOf(
            manifest.dealScriptHash to dealTree,
            manifest.disputeScriptHash to disputeTree,
            manifest.permitScriptHash to permitTree,
            manifest.poolScriptHash to poolTree,
            manifest.vaultScriptHash to vaultTree,
            manifest.actionScripts.getValue(manifest.openDisputeActionNft) to openDisputeTree,
            manifest.actionScripts.getValue(manifest.topUpActionNft) to topUpTree,
        ) + additionalTrees,
        avlTrees = emptyMap(),
        groups = emptyMap(),
        avlTreeResolver = { scriptHash, encoded ->
            if (scriptHash == manifest.poolScriptHash) SigmaBridge.avlTreeFromDigest(encoded, 40, 32)
            else SigmaBridge.avlTreeFromDigest(encoded, 8, 32)
        },
        groupResolver = SigmaBridge::groupElement,
    )

    private fun hash(tree: sigma.ast.ErgoTree): String = SigmaBridge.blake2b256(tree.bytes()).toHex()
    private fun bytes(hex: String) = ConstValue.Bytes(hex.hexToBytes())
}
