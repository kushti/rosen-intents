package p2pgate.rosen.operator

import java.io.File
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.impl.ErgoTreeContract
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.ContractParams
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

fun main(args: Array<String>) {
    require(args.size in 2..3) { "usage: RosenLiveDeploy <assets.json> <funding-address> [default|five-block]" }
    writeLiveDeploymentRequests(File(args[0]), args[1], RosenTiming.named(args.getOrNull(2)))
}

fun writeLiveDeploymentRequests(assetsFile: File, fundingAddress: String, timing: RosenTiming): DeploymentManifest {
    val assets = Json.parseToJsonElement(assetsFile.readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val output = assetsFile.absoluteFile.parentFile
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds, timing)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val admitTree = ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.permitTree.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(manifest.permitMinNanoErg),
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(manifest.admitOperatorActionNft.hexToBytes()),
    ), ContractParams.NETWORK_PREFIX_MAINNET)
    val sourceReportTree = ContractCompiler.compileResourceV6("rosen_deal_source_report.es", liveActionConstants(manifest, contracts), ContractParams.NETWORK_PREFIX_MAINNET)
    val serviceMergeTree = ContractCompiler.compileResourceV6("rosen_deal_service_merge.es", liveActionConstants(manifest, contracts), ContractParams.NETWORK_PREFIX_MAINNET)
    val noDealTree = ContractCompiler.compileResourceV6("rosen_deal_no_deal_merge.es", liveActionConstants(manifest, contracts), ContractParams.NETWORK_PREFIX_MAINNET)
    val payoutTree = ContractCompiler.compileResourceV6("rosen_deal_user_payout.es", liveActionConstants(manifest, contracts), ContractParams.NETWORK_PREFIX_MAINNET)
    val actionTrees = mapOf(
        manifest.admitOperatorActionNft to admitTree,
        manifest.sourceReportActionNft to sourceReportTree,
        manifest.openDisputeActionNft to contracts.openDisputeTree,
        manifest.serviceMergeActionNft to serviceMergeTree,
        manifest.noDealMergeActionNft to noDealTree,
        manifest.userPayoutActionNft to payoutTree,
        manifest.dissolveActionNft to contracts.dissolveActionTree,
    )
    actionTrees.forEach { (nft, tree) ->
        require(manifest.actionScripts[nft] == SigmaBridge.blake2b256(tree.bytes()).toHex()) { "action script hash mismatch $nft" }
    }
    output.mkdirs()
    val poolAddress = ErgoTreeContract(contracts.poolTree, NetworkType.MAINNET).toAddress().toString()
    val poolRequest = buildJsonObject {
        put("requests", buildJsonArray {
            add(buildJsonObject {
                put("address", JsonPrimitive(poolAddress))
                put("value", JsonPrimitive(manifest.trackerMinNanoErg))
                put("assets", buildJsonArray {
                    add(asset(poolNft, 1))
                    add(asset(disputeToken, manifest.initialDisputeTokens))
                    add(asset(operatorToken, manifest.initialOperatorTokens))
                })
                put("registers", buildJsonObject {
                    put("R4", register(SigmaBridge.bytesCollConst(List(8) { ByteArray(0) })))
                    put("R5", register(SigmaBridge.avlConst(SigmaBridge.avlEmptyInsertOnly(40, 32).tree())))
                    put("R6", register(SigmaBridge.longCollConst(listOf(0, 5, manifest.timing.votingPeriod, manifest.operatorRsnStake, manifest.operatorErgStake))))
                    put("R7", register(SigmaBridge.bytesConst(manifest.uiRecipientHash)))
                    put("R8", register(SigmaBridge.bytesConst(manifest.rsnTokenId.hexToBytes())))
                    put("R9", register(SigmaBridge.bytesCollConst(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes()))))
                })
            })
        })
        put("fee", JsonPrimitive(1_000_000))
    }
    output.resolve("pool-genesis.json").writeText(poolRequest.toString())
    val actionRequests = actionTrees.map { (nft, tree) ->
        val address = ErgoTreeContract(tree, NetworkType.MAINNET).toAddress().toString()
        nft to buildJsonObject {
            put("requests", buildJsonArray {
                add(buildJsonObject {
                    put("address", JsonPrimitive(address))
                    put("value", JsonPrimitive(manifest.trackerMinNanoErg))
                    put("assets", buildJsonArray { add(asset(nft, 1)) })
                })
            })
            put("fee", JsonPrimitive(1_000_000))
        }
    }.toMap()
    output.resolve("action-genesis.json").writeText(JsonObject(actionRequests).toString())
    output.resolve("manifest.json").writeText(JsonObject(mapOf(
        "poolNftId" to JsonPrimitive(poolNft),
        "disputeTokenId" to JsonPrimitive(disputeToken),
        "operatorTokenId" to JsonPrimitive(operatorToken),
        "rsnTokenId" to JsonPrimitive(testRsn),
        "operatorRsnStake" to JsonPrimitive(1),
        "operatorErgStake" to JsonPrimitive(10_000_000),
        "emptyTree" to JsonPrimitive(manifest.emptyTree.toHex()),
        "poolScriptHash" to JsonPrimitive(manifest.poolScriptHash),
        "vaultScriptHash" to JsonPrimitive(manifest.vaultScriptHash),
        "dealScriptHash" to JsonPrimitive(manifest.dealScriptHash),
        "disputeScriptHash" to JsonPrimitive(manifest.disputeScriptHash),
        "permitScriptHash" to JsonPrimitive(manifest.permitScriptHash),
        "actionScripts" to JsonObject(manifest.actionScripts.mapValues { JsonPrimitive(it.value) }),
        "timing" to Json.encodeToJsonElement(manifest.timing),
        "poolAddress" to JsonPrimitive(poolAddress),
        "actionAddresses" to JsonObject(actionTrees.mapValues { JsonPrimitive(ErgoTreeContract(it.value, NetworkType.MAINNET).toAddress().toString()) }),
    )).toString())
    println(output.resolve("manifest.json").path)
    return manifest
}

fun liveManifest(poolNft: String, disputeToken: String, operatorToken: String, testRsn: String, fundingAddress: String, actionIds: List<String>, timing: RosenTiming = RosenTiming.DEFAULT): DeploymentManifest {
    require(actionIds.size == 7) { "live manifest requires seven action NFT ids" }
    val actionNfts = mapOf(
        "SOURCE_REPORT_ACTION_NFT" to actionIds[1],
        "OPEN_DISPUTE_ACTION_NFT" to actionIds[2],
        "NO_DEAL_MERGE_ACTION_NFT" to actionIds[4],
        "SERVICE_MERGE_ACTION_NFT" to actionIds[3],
        "USER_PAYOUT_ACTION_NFT" to actionIds[5],
    )
    val deal = ContractCompiler.compileResourceV6("rosen_deal.es", actionNfts.mapValues { ConstValue.Bytes(it.value.hexToBytes()) }, ContractParams.NETWORK_PREFIX_MAINNET)
    val dispute = ContractCompiler.compileResourceV6("rosen_dispute.es", actionNfts.mapValues { ConstValue.Bytes(it.value.hexToBytes()) } + timing.compilerConstants(), ContractParams.NETWORK_PREFIX_MAINNET)
    val permit = ContractCompiler.compileResourceV6("rosen_permit.es", mapOf(
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(actionIds[6].hexToBytes()),
    ), ContractParams.NETWORK_PREFIX_MAINNET)
    val pool = ContractCompiler.compileResourceV6("rosen_pool.es", actionNfts.mapValues { ConstValue.Bytes(it.value.hexToBytes()) } + timing.compilerConstants() + mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
        "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(actionIds[0].hexToBytes()),
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(actionIds[6].hexToBytes()),
    ), ContractParams.NETWORK_PREFIX_MAINNET)
    val dissolveAction = ContractCompiler.compileResourceV6("rosen_pool_dissolve.es", mapOf(
        "DISSOLVE_ACTION_NFT" to ConstValue.Bytes(actionIds[6].hexToBytes()),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
        "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
    ) + timing.compilerConstants(), ContractParams.NETWORK_PREFIX_MAINNET)
    val vault = ContractCompiler.compileResourceV6("rosen_vault.es", mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
        "DEAL_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        "SETTLEMENT_RESERVE" to ConstValue.LongNum(5_000_000),
        "VAULT_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("10000L"),
        "UI_RECIPIENT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(Address.create(fundingAddress).ergoAddress.script().bytes())),
    ) + timing.compilerConstants(), ContractParams.NETWORK_PREFIX_MAINNET)
    val open = ContractCompiler.compileResourceV6("rosen_deal_open_dispute.es", actionNfts.mapValues { ConstValue.Bytes(it.value.hexToBytes()) } + timing.compilerConstants() + mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000),
    ), ContractParams.NETWORK_PREFIX_MAINNET)
    val actionConstants = actionNfts.mapValues { ConstValue.Bytes(it.value.hexToBytes()) } + timing.compilerConstants() + mapOf(
        "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(deal.bytes())),
        "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(dispute.bytes())),
        "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(pool.bytes())),
        "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
        "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(1_000_000L),
        "UI_FEE_BPS" to ConstValue.LongNum(5L),
    )
    return DeploymentManifest(
        deploymentId = ByteArray(32) { 7 }, poolScriptHash = SigmaBridge.blake2b256(pool.bytes()).toHex(),
        vaultScriptHash = SigmaBridge.blake2b256(vault.bytes()).toHex(), dealScriptHash = SigmaBridge.blake2b256(deal.bytes()).toHex(),
        disputeScriptHash = SigmaBridge.blake2b256(dispute.bytes()).toHex(), permitScriptHash = SigmaBridge.blake2b256(permit.bytes()).toHex(),
        actionScripts = mapOf(
            actionIds[0] to SigmaBridge.blake2b256(ContractCompiler.compileResourceV6("rosen_pool_admit_operator.es", mapOf(
                "PERMIT_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(permit.bytes())),
                "PERMIT_MIN_NANOERG" to ConstValue.LongNum(1_000_000L),
                "ADMIT_OPERATOR_ACTION_NFT" to ConstValue.Bytes(actionIds[0].hexToBytes()),
            ), ContractParams.NETWORK_PREFIX_MAINNET).bytes()).toHex(),
            actionIds[1] to SigmaBridge.blake2b256(ContractCompiler.compileResourceV6("rosen_deal_source_report.es", actionConstants, ContractParams.NETWORK_PREFIX_MAINNET).bytes()).toHex(),
            actionIds[2] to SigmaBridge.blake2b256(open.bytes()).toHex(),
            actionIds[3] to SigmaBridge.blake2b256(ContractCompiler.compileResourceV6("rosen_deal_service_merge.es", actionConstants, ContractParams.NETWORK_PREFIX_MAINNET).bytes()).toHex(),
            actionIds[4] to SigmaBridge.blake2b256(ContractCompiler.compileResourceV6("rosen_deal_no_deal_merge.es", actionConstants, ContractParams.NETWORK_PREFIX_MAINNET).bytes()).toHex(),
            actionIds[5] to SigmaBridge.blake2b256(ContractCompiler.compileResourceV6("rosen_deal_user_payout.es", actionConstants, ContractParams.NETWORK_PREFIX_MAINNET).bytes()).toHex(),
            actionIds[6] to SigmaBridge.blake2b256(dissolveAction.bytes()).toHex(),
        ),
        admitOperatorActionNft = actionIds[0], sourceReportActionNft = actionIds[1],
        openDisputeActionNft = actionIds[2], serviceMergeActionNft = actionIds[3], noDealMergeActionNft = actionIds[4], userPayoutActionNft = actionIds[5],
        dissolveActionNft = actionIds[6],
        operatorRsnStake = 1, operatorErgStake = 10_000_000, rsnTokenId = testRsn,
        emptyTree = SigmaBridge.avlDigest(SigmaBridge.avlEmptyInsertOnly(40, 32).tree()),
        dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
        vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
        uiRecipientHash = SigmaBridge.blake2b256(Address.create(fundingAddress).ergoAddress.script().bytes()),
        timing = timing,
    )
}

private fun liveActionConstants(manifest: DeploymentManifest, contracts: RosenRuntimeContracts) = mapOf(
    "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(manifest.sourceReportActionNft.hexToBytes()),
    "OPEN_DISPUTE_ACTION_NFT" to ConstValue.Bytes(manifest.openDisputeActionNft.hexToBytes()),
    "NO_DEAL_MERGE_ACTION_NFT" to ConstValue.Bytes(manifest.noDealMergeActionNft.hexToBytes()),
    "SERVICE_MERGE_ACTION_NFT" to ConstValue.Bytes(manifest.serviceMergeActionNft.hexToBytes()),
    "USER_PAYOUT_ACTION_NFT" to ConstValue.Bytes(manifest.userPayoutActionNft.hexToBytes()),
    "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.dealTree.bytes())),
    "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.disputeTree.bytes())),
    "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.poolTree.bytes())),
    "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
    "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
    "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
)

private fun asset(id: String, amount: Long) = JsonObject(mapOf("tokenId" to JsonPrimitive(id), "amount" to JsonPrimitive(amount)))
private fun register(value: sigma.ast.EvaluatedValue<out sigma.ast.SType>) = JsonPrimitive(SigmaBridge.serializeConstant(value).toHex())
