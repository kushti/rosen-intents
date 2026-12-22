package p2pgate.rosen.operator

import java.io.File
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.appkit.impl.ErgoTreeContract
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

fun main(args: Array<String>) {
    require(args.size in 2..3) { "usage: RosenVaultLiveDeploy <output-directory> <funding-address> [default|five-block]" }
    writeVaultLiveDeployment(File(args[0]), args[1], RosenTiming.named(args.getOrNull(2)))
}

fun writeVaultLiveDeployment(directory: File, fundingAddress: String, timing: RosenTiming) {
    val output = directory.absoluteFile
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val vaultAssets = Json.parseToJsonElement(output.resolve("vault-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds, timing)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val collateral = vaultAssets.getValue("collateral").jsonObject
    val vaultNft = vaultAssets.getValue("vaultNft").jsonObject
    val dealToken = vaultAssets.getValue("dealToken").jsonObject
    val ownerKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
    val address = ErgoTreeContract(contracts.vaultTree, NetworkType.MAINNET).toAddress().toString()
    val request = buildJsonObject {
        put("requests", buildJsonArray {
            add(buildJsonObject {
                put("address", JsonPrimitive(address))
                put("value", JsonPrimitive(20_000_000L))
                put("assets", buildJsonArray {
                    add(asset(vaultNft.getValue("tokenId").jsonPrimitive.content, 1))
                    add(asset(collateral.getValue("tokenId").jsonPrimitive.content, collateral.getValue("amount").jsonPrimitive.long))
                    add(asset(dealToken.getValue("tokenId").jsonPrimitive.content, dealToken.getValue("amount").jsonPrimitive.long))
                })
                put("registers", buildJsonObject {
                    put("R4", register(SigmaBridge.geConst(SigmaBridge.groupElement(ownerKey))))
                    put("R5", register(SigmaBridge.avlConst(SigmaBridge.avlEmptyInsertOnly().tree())))
                    put("R6", register(SigmaBridge.longConst(-1)))
                    put("R7", register(SigmaBridge.longConst(0)))
                    put("R8", register(SigmaBridge.longCollConst(listOf(0, 0))))
                    put("R9", register(SigmaBridge.bytesConst(poolNft.hexToBytes())))
                })
            })
        })
        put("fee", JsonPrimitive(1_000_000))
    }
    output.resolve("vault-genesis.json").writeText(request.toString())
    output.resolve("vault-deployment.json").writeText(JsonObject(mapOf(
        "vaultAddress" to JsonPrimitive(address),
        "vaultNftId" to JsonPrimitive(vaultNft.getValue("tokenId").jsonPrimitive.content),
        "collateralTokenId" to JsonPrimitive(collateral.getValue("tokenId").jsonPrimitive.content),
        "dealTokenId" to JsonPrimitive(dealToken.getValue("tokenId").jsonPrimitive.content),
        "valueNanoErg" to JsonPrimitive(20_000_000L),
        "attestationPoolNftId" to JsonPrimitive(poolNft),
    )).toString())
    println(address)
}

private fun asset(id: String, amount: Long) = JsonObject(mapOf("tokenId" to JsonPrimitive(id), "amount" to JsonPrimitive(amount)))
private fun register(value: sigma.ast.EvaluatedValue<out sigma.ast.SType>) = JsonPrimitive(SigmaBridge.serializeConstant(value).toHex())
