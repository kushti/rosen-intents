package p2pgate.rosen.offchain

import java.io.File
import java.math.BigInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

@Serializable
data class RosenNodePreflight(
    val network: String,
    val blockVersion: Int,
    val fullHeight: Long,
    val indexedPoolBoxes: Int,
    val indexedFundingBoxes: Int,
)

suspend fun verifyMainnetNode(descriptor: RosenCanaryDescriptor, node: RosenErgoNode): RosenNodePreflight {
    val info = node.info()
    val network = info.getValue("network").jsonPrimitive.content
    require(network.equals("mainnet", ignoreCase = true)) { "node reports $network instead of mainnet" }
    val parameters = info["parameters"]?.jsonObject
    val blockVersion = (parameters?.get("blockVersion") ?: info["blockVersion"])?.jsonPrimitive?.int
        ?: error("node /info has no blockVersion")
    require(blockVersion >= 4) { "activated version 3 requires blockVersion >= 4, got $blockVersion" }
    val (poolBoxes, fundingBoxes) = node.checkBoxIndexes(descriptor.pools[0].poolNftId, descriptor.fundingAddress)
    return RosenNodePreflight(
        network = network,
        blockVersion = blockVersion,
        fullHeight = info.getValue("fullHeight").jsonPrimitive.long,
        indexedPoolBoxes = poolBoxes,
        indexedFundingBoxes = fundingBoxes,
    )
}

fun main(args: Array<String>) {
    require(args.isNotEmpty()) { usage() }
    val json = Json { prettyPrint = true }
    when (args[0]) {
        "prepare" -> {
            val descriptor = readDescriptor(args.option("--descriptor"))
            val report = descriptor.validate()
            println(json.encodeToString(RosenCostReport.serializer(), report))
        }
        "verify-node" -> {
            val descriptor = readDescriptor(args.option("--descriptor"))
            descriptor.validate()
            val nodeUrl = args.option("--node-url")
            runBlocking {
                RosenErgoNode(nodeUrl).use { node ->
                    println(json.encodeToString(RosenNodePreflight.serializer(), verifyMainnetNode(descriptor, node)))
                }
            }
        }
        "template" -> {
            val output = File(args.option("--output"))
            require(!output.exists()) { "refusing to overwrite ${output.path}" }
            output.parentFile?.mkdirs()
            output.writeText(json.encodeToString(RosenCanaryDescriptor.serializer(), exampleRosenCanaryDescriptor()) + "\n")
            println(output.path)
        }
        else -> error(usage())
    }
}

private fun readDescriptor(path: String): RosenCanaryDescriptor =
    Json.decodeFromString(RosenCanaryDescriptor.serializer(), File(path).readText())

private fun Array<String>.option(name: String): String {
    val index = indexOf(name)
    require(index >= 0 && index + 1 < size) { "$name is required" }
    return this[index + 1]
}

private fun usage(): String = "commands: prepare --descriptor <path> | verify-node --descriptor <path> --node-url <url> | template --output <path>"

fun exampleRosenCanaryDescriptor(): RosenCanaryDescriptor {
    val actionIds = (20..26).map { it.toString(16).padStart(64, '0') }
    val manifest = DeploymentManifestDto(
        poolScriptHash = "aa".repeat(32),
        vaultScriptHash = "bb".repeat(32),
        dealScriptHash = "cc".repeat(32),
        disputeScriptHash = "dd".repeat(32),
        permitScriptHash = "ee".repeat(32),
        actionScripts = actionIds.associateWith { "ab".repeat(32) },
        admitOperatorActionNft = actionIds[0],
        sourceReportActionNft = actionIds[1],
        openDisputeActionNft = actionIds[2],
        serviceMergeActionNft = actionIds[3],
        noDealMergeActionNft = actionIds[4],
        userPayoutActionNft = actionIds[5],
        dissolveActionNft = actionIds[6],
        operatorRsnStake = 50_000,
        operatorErgStake = 1_000_000,
        rsnTokenId = "06".repeat(32),
        emptyTree = "00".repeat(33),
        dealMinNanoErg = 1_000_000,
        disputeMinNanoErg = 1_000_000,
        settlementReserve = 5_000_000,
        vaultMinNanoErg = 1_000_000,
        trackerMinNanoErg = 1_000_000,
        permitMinNanoErg = 1_000_000,
        uiRecipientHash = "07".repeat(32),
    )
    return RosenCanaryDescriptor(
        network = "mainnet",
        activatedVersion = 3,
        ergoTreeVersion = 3,
        deploymentId = "09".repeat(32),
        fundingAddress = "replace-with-mainnet-funding-address",
        manifest = manifest,
        pools = listOf(
            RosenPoolDeployment("01".repeat(32), "0a".repeat(32), "0b".repeat(32), "0c".repeat(32)),
            RosenPoolDeployment("02".repeat(32), "0d".repeat(32), "0e".repeat(32), "0f".repeat(32)),
        ),
        vault = RosenVaultDeployment(
            vaultNftId = "03".repeat(32),
            collateralTokenId = "04".repeat(32),
            dealTokenId = "05".repeat(32),
            collateralAmount = 1_000_000,
            maxDeals = 8,
            valueNanoErg = 9_000_000,
            ownerPublicKey = RosenSchnorr.publicKey(BigInteger.ONE).toHex(),
            backupRecipientHash = "08".repeat(32),
            attestationPoolNftId = "01".repeat(32),
        ),
        caps = RosenCanaryCaps(
            maxMinerFeesNanoErg = 65_000_000,
            maxLockedStakeNanoErg = 50_000_000,
            maxSealedVaultNanoErg = 9_000_000,
            maxSourcePiconero = "100000000",
            maxDestinationPiconero = "100000000",
        ),
    )
}
