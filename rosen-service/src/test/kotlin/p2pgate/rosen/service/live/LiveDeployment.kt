package p2pgate.rosen.service.live

import java.io.File
import java.math.BigInteger
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.ergoplatform.appkit.Address
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.*
import p2pgate.rosen.operator.*

class LiveDeployment(
    private val root: File,
    val node: RosenErgoNode,
    private val chain: RosenNodeChainGateway,
    val fundingAddress: String,
    val operatorAddresses: List<String>,
) {
    val moneroDirectory = root.resolve("pool-monero")
    val sepoliaDirectory = root.resolve("pool-sepolia")
    val vaultDirectory = root.resolve("vault")
    val descriptorFile = root.resolve("descriptor.json")
    private val journal = RealDealJournal(root.resolve("journal.json"))

    suspend fun issueAssets() {
        require(operatorAddresses.size == 8)
        moneroDirectory.mkdirs()
        sepoliaDirectory.mkdirs()
        vaultDirectory.mkdirs()
        listOf(moneroDirectory, sepoliaDirectory).forEach { directory ->
            val poolNft = if (directory == moneroDirectory) "RosenMoneroPoolNFT" else "RosenSepoliaPoolNFT"
            val dispute = if (directory == moneroDirectory) "RosenMoneroDispute" else "RosenSepoliaDispute"
            val operator = if (directory == moneroDirectory) "RosenMoneroOperator" else "RosenSepoliaOperator"
            val prefix = if (directory == moneroDirectory) "monero" else "sepolia"
            issue(directory, "testRsn", "testRSN", "Rosen test operator stake", 0, 1_000_000_000L, "test-rsn.json")
            issue(directory, "poolNft", poolNft, "Rosen pool NFT", 0, 1)
            issue(directory, "disputeToken", dispute, "Rosen dispute token", 0, 100_000_000)
            issue(directory, "operatorToken", operator, "Rosen operator token", 0, 8)
            ACTION_NAMES.forEach { action ->
                issue(directory, "action:$action", "Rosen${prefix.replaceFirstChar { it.uppercase() }}${action.replaceFirstChar { it.uppercase() }}", "Rosen $action action NFT", 0, 1)
            }
            directory.resolve("assets.json").writeText(buildJsonObject {
                put("RosenPoolTestNFT", assetEntry(directory, "poolNft", 1))
                put("RosenDisputeToken", assetEntry(directory, "disputeToken", 100_000_000))
                put("RosenOperatorToken", assetEntry(directory, "operatorToken", 8))
            }.toString())
            directory.resolve("action-assets.json").writeText(buildJsonObject {
                ACTION_NAMES.forEach { action -> put(action, assetEntry(directory, "action:$action", 1)) }
            }.toString())
            directory.resolve("operators.json").writeText(JsonArray(operatorAddresses.mapIndexed { index, address ->
                buildJsonObject {
                    put("index", JsonPrimitive(index))
                    put("address", JsonPrimitive(address))
                }
            }).toString())
        }
        issue(vaultDirectory, "testUse", "testUSE", "Rosen test collateral", 3, 1_000_000_000_000L, "test-use.json")
        issue(vaultDirectory, "vaultNft", "RosenServiceVaultNFT", "Rosen service vault NFT", 0, 1)
        issue(vaultDirectory, "dealToken", "RosenServiceDealToken", "Rosen service deal token", 0, 8)
        vaultDirectory.resolve("vault-assets.json").writeText(buildJsonObject {
            put("collateral", assetEntry(vaultDirectory, "testUse", 10_000_000))
            put("vaultNft", assetEntry(vaultDirectory, "vaultNft", 1))
            put("dealToken", assetEntry(vaultDirectory, "dealToken", 8))
        }.toString())
        val deploymentId = Blake2b256.digest(
            "RosenLiveV1".encodeToByteArray(), requiredAsset(moneroDirectory, "poolNft").encodeToByteArray(),
            requiredAsset(sepoliaDirectory, "poolNft").encodeToByteArray(), requiredAsset(vaultDirectory, "vaultNft").encodeToByteArray(),
        ).toHex()
        journal.update("deploymentId", deploymentId)
    }

    suspend fun deploy() {
        issueAssets()
        listOf(moneroDirectory, sepoliaDirectory).forEach { directory ->
            writeLiveDeploymentRequests(directory.resolve("assets.json"), fundingAddress, TIMING)
            val poolRequest = directory.resolve("pool-genesis.json")
            sendWalletRequest(directory, "poolGenesis", poolRequest.readText())
            val actions = kotlinx.serialization.json.Json.parseToJsonElement(directory.resolve("action-genesis.json").readText()).jsonObject
            actions.forEach { (nft, request) -> sendWalletRequest(directory, nft, request.jsonObject.toString()) }
            directory.resolve("deployment-transactions.json").writeText(buildJsonObject {
                put("poolGenesis", JsonPrimitive(journal.required("${directory.name}:poolGenesis")))
                actions.forEach { (nft, _) -> put(nft, JsonPrimitive(journal.required("${directory.name}:$nft"))) }
            }.toString())
            val tracker = BasisDriver(directory, node, chain, manifest(directory), contracts(directory), fundingAddress, operatorAddresses).tracker()
            val formedCount = tracker.longs(6)[0].toInt()
            operatorAddresses.drop(formedCount).forEachIndexed { offset, address ->
                val index = formedCount + offset
                admissionDeploy(index, address, node, directory, TIMING)
                val admission = kotlinx.serialization.json.Json.parseToJsonElement(directory.resolve("admission-state.json").readText()).jsonObject
                waitErgo(admission.getValue("transactionId").jsonPrimitive.content, 1)
            }
            val formed = BasisDriver(directory, node, chain, manifest(directory), contracts(directory), fundingAddress, operatorAddresses).tracker()
            require(formed.longs(6)[0] == 8L) { "pool is not formed" }
            require(formed.byteLists(4).all { it.size == 33 })
            directory.resolve("formation.json").writeText(buildJsonObject {
                put("poolNftId", JsonPrimitive(formed.token(0).id))
                put("trackerBoxId", JsonPrimitive(formed.id))
                put("formedCount", JsonPrimitive(8))
                put("quorum", JsonPrimitive(5))
                put("votingPeriod", JsonPrimitive(TIMING.votingPeriod))
            }.toString())
        }
        moneroDirectory.resolve("assets.json").copyTo(vaultDirectory.resolve("assets.json"), overwrite = true)
        moneroDirectory.resolve("action-assets.json").copyTo(vaultDirectory.resolve("action-assets.json"), overwrite = true)
        writeVaultLiveDeployment(vaultDirectory, fundingAddress, TIMING)
        val vaultTxid = sendWalletRequest(vaultDirectory, "vaultGenesis", vaultDirectory.resolve("vault-genesis.json").readText())
        val vaultTransaction = waitErgo(vaultTxid)
        val vaultBoxId = vaultTransaction.getValue("outputs").jsonArray.single {
            it.jsonObject["assets"]?.jsonArray.orEmpty().any { asset -> asset.jsonObject["tokenId"]?.jsonPrimitive?.content == descriptorVaultNft() }
        }.jsonObject.getValue("boxId").jsonPrimitive.content
        BasisDriver(vaultDirectory, node, chain, manifest(moneroDirectory), contracts(moneroDirectory), fundingAddress, operatorAddresses).updateState(mapOf(
            "vaultBoxId" to JsonPrimitive(vaultBoxId),
        ))
        writeDescriptor()
    }

    suspend fun nodeHeight() = node.fullHeight() - 200

    fun manifest(directory: File): DeploymentManifest {
        val assets = kotlinx.serialization.json.Json.parseToJsonElement(directory.resolve("assets.json").readText()).jsonObject
        val actionAssets = kotlinx.serialization.json.Json.parseToJsonElement(directory.resolve("action-assets.json").readText()).jsonObject
        val testRsn = kotlinx.serialization.json.Json.parseToJsonElement(directory.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
        val actionIds = ACTION_NAMES.map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
        return liveManifest(
            assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content,
            assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content,
            assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content,
            testRsn, fundingAddress, actionIds, TIMING,
        ).copy(deploymentId = journal.required("deploymentId").hexToBytes())
    }

    fun contracts(directory: File) = RosenRuntimeContracts(manifest(directory), "mainnet")

    fun writeDescriptor() {
        val manifest = manifest(moneroDirectory)
        val dto = DeploymentManifestDto(
            poolScriptHash = manifest.poolScriptHash,
            vaultScriptHash = manifest.vaultScriptHash,
            dealScriptHash = manifest.dealScriptHash,
            disputeScriptHash = manifest.disputeScriptHash,
            permitScriptHash = manifest.permitScriptHash,
            actionScripts = manifest.actionScripts,
            admitOperatorActionNft = manifest.admitOperatorActionNft,
            sourceReportActionNft = manifest.sourceReportActionNft,
            openDisputeActionNft = manifest.openDisputeActionNft,
            serviceMergeActionNft = manifest.serviceMergeActionNft,
            noDealMergeActionNft = manifest.noDealMergeActionNft,
            userPayoutActionNft = manifest.userPayoutActionNft,
            dissolveActionNft = manifest.dissolveActionNft,
            initialDisputeTokens = manifest.initialDisputeTokens,
            initialOperatorTokens = manifest.initialOperatorTokens,
            operatorRsnStake = manifest.operatorRsnStake,
            operatorErgStake = manifest.operatorErgStake,
            rsnTokenId = manifest.rsnTokenId,
            emptyTree = manifest.emptyTree.toHex(),
            dealMinNanoErg = manifest.dealMinNanoErg,
            disputeMinNanoErg = manifest.disputeMinNanoErg,
            settlementReserve = manifest.settlementReserve,
            vaultMinNanoErg = manifest.vaultMinNanoErg,
            trackerMinNanoErg = manifest.trackerMinNanoErg,
            permitMinNanoErg = manifest.permitMinNanoErg,
            uiRecipientHash = manifest.uiRecipientHash.toHex(),
            feeOutputNanoErg = manifest.feeOutputNanoErg,
            uiFeeBps = manifest.uiFeeBps,
            timing = manifest.timing,
        )
        val descriptor = RosenCanaryDescriptor(
            network = "mainnet",
            activatedVersion = 3,
            ergoTreeVersion = 3,
            deploymentId = journal.required("deploymentId"),
            dealCount = 3,
            evidenceMode = RosenEvidenceMode.REAL,
            fundingAddress = fundingAddress,
            manifest = dto,
            pools = listOf(moneroDirectory, sepoliaDirectory).map { directory ->
                val manifest = manifest(directory)
                RosenPoolDeployment(
                    requiredAsset(directory, "poolNft"), requiredAsset(directory, "disputeToken"),
                    requiredAsset(directory, "operatorToken"), manifest.uiRecipientHash.toHex(),
                )
            },
            vault = RosenVaultDeployment(
                vaultNftId = requiredAsset(vaultDirectory, "vaultNft"),
                collateralTokenId = requiredAsset(vaultDirectory, "testUse"),
                dealTokenId = requiredAsset(vaultDirectory, "dealToken"),
                collateralAmount = 10_000_000,
                maxDeals = 8,
                valueNanoErg = 20_000_000,
                ownerPublicKey = (Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray).toHex(),
                backupRecipientHash = manifest.uiRecipientHash.toHex(),
                attestationPoolNftId = requiredAsset(moneroDirectory, "poolNft"),
            ),
            caps = RosenCanaryCaps(100_000_000, 200_000_000, 20_000_000, "500000000000", "500000000000"),
        )
        descriptor.validate()
        descriptorFile.writeText(kotlinx.serialization.json.Json.encodeToString(RosenCanaryDescriptor.serializer(), descriptor))
    }

    fun descriptor(): RosenCanaryDescriptor = kotlinx.serialization.json.Json.decodeFromString(RosenCanaryDescriptor.serializer(), descriptorFile.readText())

    suspend fun waitErgo(txid: String, confirmations: Int = 1, timeoutMs: Long = 600_000): JsonObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val transaction = node.transactionById(txid)
            if (transaction != null && transaction["inclusionHeight"]?.jsonPrimitive != null) return transaction
            delay(2_000)
        }
        error("timed out waiting for Ergo transaction $txid")
    }

    private suspend fun issue(directory: File, key: String, name: String, description: String, decimals: Int, amount: Long, fileName: String? = null) {
        if (fileName != null && directory.resolve(fileName).exists()) return
        val txid = journal.transactionId("${directory.name}:$key") {
            val request = buildJsonObject {
                put("requests", buildJsonArray {
                    add(buildJsonObject {
                        put("address", fundingAddress)
                        put("ergValue", 1_000_000L)
                        put("amount", amount)
                        put("name", name)
                        put("description", description)
                        put("decimals", decimals)
                    })
                })
                put("fee", 1_000_000L)
            }
            node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
        }
        val transaction = waitErgo(txid)
        val tokenId = transaction.getValue("inputs").jsonArray.first().jsonObject.getValue("boxId").jsonPrimitive.content
        journal.update("${directory.name}:${key}:token", tokenId)
        val entry = buildJsonObject {
            put("tokenId", tokenId)
            put("transactionId", txid)
            put("amount", amount)
        }
        if (fileName != null) directory.resolve(fileName).writeText(entry.toString())
    }

    private suspend fun sendWalletRequest(directory: File, name: String, body: String): String {
        val txid = journal.transactionId("${directory.name}:$name") {
            node.postJson("/wallet/transaction/send", kotlinx.serialization.json.Json.parseToJsonElement(body)).jsonPrimitive.content
        }
        waitErgo(txid)
        journal.update("${directory.name}:$name:confirmed", txid)
        return txid
    }

    private fun descriptorVaultNft() = journal.required("vault:vaultNft:token")

    private fun assetEntry(directory: File, key: String, amount: Long) = buildJsonObject {
        put("tokenId", journal.required("${directory.name}:${key}:token"))
        put("transactionId", journal.required("${directory.name}:$key"))
        put("amount", amount)
    }

    private fun requiredAsset(directory: File, key: String) = journal.required("${directory.name}:${key}:token")

    companion object {
        val TIMING = RosenTiming.FIVE_BLOCK_PROTOCOL_CANARY
        val ACTION_NAMES = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
    }
}
