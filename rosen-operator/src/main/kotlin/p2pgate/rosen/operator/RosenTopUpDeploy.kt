package p2pgate.rosen.operator

import java.io.File
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

fun main(args: Array<String>) = runBlocking {
    require(args.size == 3 || args.size == 4) { "usage: RosenTopUpDeploy <node-url> <api-key> <output-directory> [amount-nanoerg]" }
    val node = RosenErgoNode(args[0], args[1])
    val chain = RosenNodeChainGateway(node)
    val output = File(args[2]).absoluteFile
    val amount = args.getOrNull(3)?.toLong() ?: 1_000_000L
    require(amount > 0)
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "topUp")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val formation = Json.parseToJsonElement(output.resolve("formation.json").readText()).jsonObject
    val trackerId = formation.getValue("trackerBoxId").jsonPrimitive.content
    val deployment = Json.parseToJsonElement(output.resolve("deployment-transactions.json").readText()).jsonObject
    val actionId = node.getJson("/blockchain/box/unspent/byTokenId/${manifest.topUpActionNft}?limit=100").jsonArray.single()
        .jsonObject.getValue("boxId").jsonPrimitive.content
    val trackerJson = node.boxById(trackerId)
    val actionJson = node.boxById(actionId)
    val tracker = chain.parseBox(trackerJson, trackerId)
    val action = chain.parseBox(actionJson, actionId)
    require(tracker.scriptHash == manifest.poolScriptHash) { "deployed tracker does not match manifest" }
    require(action.scriptHash == manifest.actionScripts.getValue(manifest.topUpActionNft)) { "deployed top-up action does not match manifest" }
    val indexer = RosenIndexer(manifest)
    indexer.pools[poolNft] = TrackedPool(tracker)
    indexer.registerActionGenesis(action, manifest.topUpActionNft)
    val fundingTree = Address.create(fundingAddress).ergoAddress.script()
    val fundingHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()
    val fundingCandidates = node.unconfirmedOutputsByErgoTree(fundingTree.bytes().toHex())
        .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") } +
        node.unspentByAddress(fundingAddress).map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
    val funding = fundingCandidates
        .firstOrNull { it.scriptHash == fundingHash && it.value >= amount + 1_000_000L && node.unconfirmedInputByBoxId(it.id) == null }
        ?: error("no top-up funding box")
    val height = maxOf(node.fullHeight(), tracker.creationHeight, action.creationHeight, funding.creationHeight)
    val transaction = RosenTransactionFactory.topUpPool(indexer, indexer.pools.getValue(poolNft), funding, amount, "pool-top-up", height)
    val changeValue = funding.value - amount - 1_000_000L
    require(changeValue >= 0) { "insufficient top-up funding" }
    val change = if (changeValue > 0) {
        listOf(funding.copy(id = "pool-top-up:change", value = changeValue, creationHeight = height))
    } else {
        require(funding.tokens.isEmpty()) { "change is required to preserve funding assets" }
        emptyList()
    }
    val complete = transaction.copy(outputs = transaction.outputs + change + RosenLiveTransactionSupport.minerFeeBox("pool-top-up", height))
    val deployedTrees = mapOf(
        fundingHash to fundingTree,
        tracker.scriptHash to sigma.ast.ErgoTree.fromHex(trackerJson.getValue("ergoTree").jsonPrimitive.content),
        action.scriptHash to sigma.ast.ErgoTree.fromHex(actionJson.getValue("ergoTree").jsonPrimitive.content),
        RosenLiveTransactionSupport.minerFeeScriptHash to RosenLiveTransactionSupport.minerFeeTree,
    )
    val adapter = contracts.adapter(deployedTrees, setOf(tracker.scriptHash))
    val types = mapOf(
        0 to RosenContextTypes(byteVariables = setOf(0)),
        2 to RosenContextTypes(byteVariables = setOf(0, 12)),
    )
    val signingRequest = RosenLiveTransactionSupport.signingRequest(
        complete, types, adapter, deployedTrees, Address.create(fundingAddress), NetworkType.MAINNET,
    )
    output.resolve("top-up-signing-request.json").writeText(signingRequest.toString())
    val signed = node.postJson("/wallet/transaction/sign", signingRequest)
    output.resolve("top-up-signed.json").writeText(signed.toString())
    val submitted = node.postJson("/transactions", signed)
    val txid = submitted.jsonPrimitive.content
    val mempool = node.getJson("/transactions/unconfirmed/byTransactionId/$txid").jsonObject
    val newTracker = mempool.getValue("outputs").jsonArray.first {
        it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == poolNft }
    }.jsonObject
    val newAction = mempool.getValue("outputs").jsonArray.first {
        it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == manifest.topUpActionNft }
    }.jsonObject
    output.resolve("top-up-state.json").writeText(JsonObject(mapOf(
        "transactionId" to JsonPrimitive(txid),
        "trackerId" to JsonPrimitive(newTracker.getValue("boxId").jsonPrimitive.content),
        "topUpActionId" to JsonPrimitive(newAction.getValue("boxId").jsonPrimitive.content),
        "previousValue" to JsonPrimitive(tracker.value),
        "newValue" to JsonPrimitive(newTracker.getValue("value").jsonPrimitive.long),
        "amount" to JsonPrimitive(amount),
    )).toString())
    println(txid)
    node.close()
}
