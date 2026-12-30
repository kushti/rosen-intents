package p2pgate.rosen.operator

import java.io.File
import java.math.BigInteger
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

fun main(args: Array<String>) = runBlocking {
    require(args.size in 4..6) { "usage: RosenAdmissionDeploy <index> <operator-address> <node-url> <api-key> [output-directory] [default|five-block]" }
    val node = RosenErgoNode(args[2], args[3])
    try {
        admissionDeploy(
            args[0].toInt(), args[1], node,
            File(args.getOrNull(4) ?: "/home/kushti/ergo/intents/build/rosen-test-pool"),
            RosenTiming.named(args.getOrNull(5)),
        )
    } finally {
        node.close()
    }
}

suspend fun admissionDeploy(index: Int, operatorAddress: String, node: RosenErgoNode, outputDirectory: File, timing: RosenTiming) {
    val chain = RosenNodeChainGateway(node)
    val output = outputDirectory.absoluteFile
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, operatorAddress, actionIds, timing)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val deployment = Json.parseToJsonElement(output.resolve("deployment-transactions.json").readText()).jsonObject
    val stateFile = output.resolve("admission-state.json")
    val broadcastFile = output.resolve("admission-$index-transaction-id")
    if (broadcastFile.exists()) {
        val txid = broadcastFile.readText().trim()
        val confirmed = node.transactionById(txid) ?: node.getJson("/transactions/unconfirmed/byTransactionId/$txid").jsonObject
        val newTracker = confirmed.getValue("outputs").jsonArray.first {
            it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == poolNft }
        }.jsonObject
        val newAction = confirmed.getValue("outputs").jsonArray.first {
            it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == manifest.admitOperatorActionNft }
        }.jsonObject
        stateFile.writeText(JsonObject(mapOf(
            "trackerId" to JsonPrimitive(newTracker.getValue("boxId").jsonPrimitive.content),
            "admitActionId" to JsonPrimitive(newAction.getValue("boxId").jsonPrimitive.content),
            "operatorIndex" to JsonPrimitive(index),
            "operatorAddress" to JsonPrimitive(operatorAddress),
            "transactionId" to JsonPrimitive(txid),
        )).toString())
        println(txid)
        return
    }
    val state = if (stateFile.exists()) Json.parseToJsonElement(stateFile.readText()).jsonObject else JsonObject(emptyMap())
    val trackerId = state["trackerId"]?.jsonPrimitive?.content ?: outputBoxId(node, deployment.getValue("poolGenesis").jsonPrimitive.content, poolNft)
    val actionId = state["admitActionId"]?.jsonPrimitive?.content ?: outputBoxId(node, deployment.getValue(manifest.admitOperatorActionNft).jsonPrimitive.content, manifest.admitOperatorActionNft)
    val trackerJson = node.boxById(trackerId)
    val actionJson = node.boxById(actionId)
    val tracker = chain.parseBox(trackerJson, trackerId)
    val action = chain.parseBox(actionJson, actionId)
    require(tracker.scriptHash == manifest.poolScriptHash) { "deployed tracker does not match manifest" }
    require(action.scriptHash == manifest.actionScripts.getValue(manifest.admitOperatorActionNft)) { "deployed admission action does not match manifest" }
    val indexer = RosenIndexer(manifest)
    indexer.pools[poolNft] = TrackedPool(tracker)
    indexer.registerActionGenesis(action, manifest.admitOperatorActionNft)
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val funding = fundingBox(chain, fundingAddress, testRsn, manifest)
    val height = maxOf(node.fullHeight(), tracker.creationHeight, action.creationHeight, funding.creationHeight)
    val transaction = RosenDeploymentFactory.admitOperator(indexer, poolNft, funding, index, BigInteger.ONE, "admission-$index", height, operatorKey = publicKeyBytes(operatorAddress))
    val changeValue = funding.value - (manifest.permitMinNanoErg + manifest.operatorErgStake) - 1_000_000L
    require(changeValue >= 0) { "insufficient admission funding" }
    val change = if (changeValue > 0) {
        val changeTokens = funding.tokens.mapNotNull { token ->
            if (token.id == testRsn) {
                val remaining = token.amount - manifest.operatorRsnStake
                if (remaining > 0) token.copy(amount = remaining) else null
            } else token
        }
        listOf(funding.copy(id = "admission-$index:change", value = changeValue, creationHeight = height, tokens = changeTokens))
    } else emptyList()
    val feeHash = RosenLiveTransactionSupport.minerFeeScriptHash
    val fee = RosenLiveTransactionSupport.minerFeeBox("admission-$index", height)
    val complete = transaction.copy(outputs = transaction.outputs + change + fee)
    val fundingTree = Address.create(fundingAddress).ergoAddress.script()
    val fundingHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()
    val deployedTrees = mapOf(
        fundingHash to fundingTree,
        tracker.scriptHash to sigma.ast.ErgoTree.fromHex(trackerJson.getValue("ergoTree").jsonPrimitive.content),
        action.scriptHash to sigma.ast.ErgoTree.fromHex(actionJson.getValue("ergoTree").jsonPrimitive.content),
        feeHash to RosenLiveTransactionSupport.minerFeeTree,
    )
    val adapter = contracts.adapter(deployedTrees, setOf(tracker.scriptHash))
    val types = mapOf(
        0 to RosenContextTypes(byteVariables = setOf(0, 1, 3, 12)),
        2 to RosenContextTypes(byteVariables = setOf(0, 1, 3, 12)),
    )
    val signingRequest = RosenLiveTransactionSupport.signingRequest(
        complete, types, adapter, deployedTrees + mapOf(manifest.permitScriptHash to contracts.permitTree),
        Address.create(fundingAddress), NetworkType.MAINNET,
    )
    output.resolve("admission-$index-signing-request.json").writeText(signingRequest.toString())
    val signed = node.postJson("/wallet/transaction/sign", signingRequest)
    output.resolve("admission-$index-signed.json").writeText(signed.toString())
    val signedId = signed.jsonObject.getValue("id").jsonPrimitive.content
    broadcastFile.writeText(signedId)
    val submitted = node.postJson("/transactions", signed)
    val txid = submitted.jsonPrimitive.content
    val confirmed = node.getJson("/transactions/unconfirmed/byTransactionId/$txid")
    val newTracker = confirmed.jsonObject["outputs"]?.jsonArray?.firstOrNull { it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == poolNft } }
        ?: error("tracker output missing")
    val newAction = confirmed.jsonObject["outputs"]?.jsonArray?.firstOrNull { it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == manifest.admitOperatorActionNft } }
        ?: error("admit action output missing")
    stateFile.writeText(JsonObject(mapOf(
        "trackerId" to JsonPrimitive(newTracker.jsonObject.getValue("boxId").jsonPrimitive.content),
        "admitActionId" to JsonPrimitive(newAction.jsonObject.getValue("boxId").jsonPrimitive.content),
        "operatorIndex" to JsonPrimitive(index),
        "operatorAddress" to JsonPrimitive(operatorAddress),
        "transactionId" to JsonPrimitive(txid),
    )).toString())
    println(txid)
}

private fun fundingBox(chain: RosenNodeChainGateway, address: String, rsn: String, manifest: DeploymentManifest): RosenBox {
    val node = chain.node
    return runBlocking {
        val candidates = node.unconfirmedOutputsByTokenId(rsn).map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
        val unconfirmed = candidates.firstOrNull { it.value >= manifest.permitMinNanoErg + manifest.operatorErgStake + 1_000_000L && it.tokens.any { token -> token.id == rsn && token.amount >= manifest.operatorRsnStake } }
        if (unconfirmed != null) return@runBlocking unconfirmed
        node.unspentByAddress(address).toList().map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .firstOrNull { it.value >= manifest.permitMinNanoErg + manifest.operatorErgStake + 1_000_000L && it.tokens.any { token -> token.id == rsn && token.amount >= manifest.operatorRsnStake } }
            ?: error("no admission funding box with exact RSN and ERG")
    }
}

private suspend fun outputBoxId(node: RosenErgoNode, transactionId: String, tokenId: String): String {
    val transaction = runCatching { node.getJson("/transactions/unconfirmed/byTransactionId/$transactionId").jsonObject }
        .getOrElse { node.getJson("/blockchain/transaction/byId/$transactionId").jsonObject }
    return transaction.getValue("outputs").jsonArray.first {
        it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == tokenId }
    }.jsonObject.getValue("boxId").jsonPrimitive.content
}

private fun publicKeyBytes(address: String): ByteArray = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
