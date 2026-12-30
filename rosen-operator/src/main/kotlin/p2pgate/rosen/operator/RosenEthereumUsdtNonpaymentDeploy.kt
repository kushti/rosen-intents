package p2pgate.rosen.operator

import java.io.File
import java.nio.ByteBuffer
import io.ktor.client.plugins.HttpRequestTimeoutException
import org.ergoplatform.appkit.Address
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.offchain.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

internal const val ETHEREUM_USDT_RAW = 100_000_000L
internal const val USDT_NONPAYMENT_TESTUSD_RAW = 10_000L
internal const val USDT_NONPAYMENT_VAULT_TESTUSD_RAW = 20_000L
internal const val ETHEREUM_USDT_CONTRACT = "dac17f958d2ee523a2206206994597c13d831ec7"
internal const val ETHEREUM_USDT_ASSET_ID = "000000000000000000000000$ETHEREUM_USDT_CONTRACT"
internal const val USDT_NONPAYMENT_TESTUSD_TOKEN = "0008349666b003fceae10b3cf64dec9a55f1064ef921ead7741d0eabf521e0ac"
internal const val USDT_NONPAYMENT_USER_ETHEREUM = "1111111111111111111111111111111111111111"
internal const val USDT_NONPAYMENT_SERVICE_ETHEREUM = "2222222222222222222222222222222222222222"

internal fun ethereumUsdtNonpaymentTerms(
    vaultNft: String,
    poolNft: String,
    testUsdToken: String,
    userErgoAddress: String,
    backupRecipientHash: String,
    signedAt: Long,
    maxDisputeNanoErg: Long,
): RosenDealTerms {
    val vaultId = vaultNft.hexToBytes()
    val userScript = Address.create(userErgoAddress).ergoAddress.script().bytes()
    return RosenDealTerms(
        vaultId = vaultId,
        nonce = 0,
        sourceChain = 6,
        sourceAsset = ETHEREUM_USDT_ASSET_ID.hexToBytes(),
        sourceAddress = ChainRecipient.commitment(
            "ethereum", 6, 0, vaultId, 0, USDT_NONPAYMENT_USER_ETHEREUM.hexToBytes(), ETHEREUM_USDT_RAW,
        ),
        serviceDepositAddress = ChainRecipient.commitment(
            "ethereum", 6, 1, vaultId, 0, USDT_NONPAYMENT_SERVICE_ETHEREUM.hexToBytes(), ETHEREUM_USDT_RAW,
        ),
        backupRecipientHash = backupRecipientHash.hexToBytes(),
        sourceAmount = ETHEREUM_USDT_RAW,
        destinationChain = 4,
        destinationAsset = testUsdToken.hexToBytes(),
        receivingAddress = ChainRecipient.commitment("ergo", 4, 2, vaultId, 0, userScript, USDT_NONPAYMENT_TESTUSD_RAW),
        minimumReceiveAmount = USDT_NONPAYMENT_TESTUSD_RAW,
        signedAt = signedAt,
        sourcePoolId = poolNft.hexToBytes(),
        destinationPoolId = poolNft.hexToBytes(),
        payoutAmount = USDT_NONPAYMENT_TESTUSD_RAW,
        maxDisputeNanoErg = maxDisputeNanoErg,
    )
}

private class EthereumUsdtNonpaymentDriver(
    private val output: File,
    private val node: RosenErgoNode,
    private val chain: RosenNodeChainGateway,
    private val fundingAddress: String,
    private val operatorAddresses: List<String>,
) {
    private val journal = RealDealJournal(output.resolve("basis-state.json"))
    private val deploymentLock = Any()
    private val timing = RosenTiming.FIVE_BLOCK_CANARY
    private val manifest by lazy {
        val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
        val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
        val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
        val actionIds = ACTION_NAMES.map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
        liveManifest(
            assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content,
            assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content,
            assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content,
            testRsn, fundingAddress, actionIds, timing,
        )
    }
    private val contracts by lazy { RosenRuntimeContracts(manifest, "mainnet") }
    private val basis by lazy { BasisDriver(output, node, chain, manifest, contracts, fundingAddress, operatorAddresses) }
    private val poolNft by lazy {
        Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
            .getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    }

    suspend fun execute(stage: String) {
        when (stage) {
            "assets" -> assets()
            "requests" -> requests()
            "genesis" -> genesis()
            "admissions" -> admissions()
            "vault" -> vault()
            "preflight" -> preflight()
            "commit" -> commit()
            "await" -> awaitTimeout()
            "refund" -> refund()
            "verify" -> verify()
            else -> error("unknown Ethereum USDT non-payment stage $stage")
        }
    }

    private suspend fun assets() {
        if (output.resolve("assets.json").exists()) {
            println(poolNft)
            return
        }
        val fundingBoxes = node.unspentByAddress(fundingAddress).toList()
        val nanoErg = fundingBoxes.sumOf { it.getValue("value").jsonPrimitive.long }
        val testUsd = fundingBoxes.flatMap { it["assets"]?.jsonArray.orEmpty() }
            .filter { it.jsonObject["tokenId"]?.jsonPrimitive?.content == USDT_NONPAYMENT_TESTUSD_TOKEN }
            .sumOf { it.jsonObject.getValue("amount").jsonPrimitive.long }
        require(nanoErg >= 150_000_000L) { "at least 0.15 confirmed ERG is required for the isolated canary" }
        require(testUsd >= USDT_NONPAYMENT_VAULT_TESTUSD_RAW) { "insufficient free testUSD for vault collateral" }

        issueAsset("testRsn", "testRSN", "Five-block Rosen canary operator stake", 8)
        issueAsset("poolNft", "RosenUsdtPoolNFT", "Five-block USDT canary pool NFT", 1)
        issueAsset("disputeToken", "RosenUsdtDispute", "Five-block USDT canary dispute token", 100_000_000)
        issueAsset("operatorToken", "RosenUsdtOperator", "Five-block USDT canary operator token", 8)
        ACTION_NAMES.forEach { action ->
            issueAsset("action:$action", "RosenUsdt${action.replaceFirstChar { it.uppercase() }}", "Five-block USDT canary $action action NFT", 1)
        }
        issueAsset("vaultNft", "RosenUsdtVaultNFT", "Five-block USDT non-payment vault NFT", 1)
        issueAsset("dealToken", "RosenUsdtDealToken", "Five-block USDT non-payment deal token", 2)

        fun assetEntry(key: String, amount: Long) = buildJsonObject {
            put("tokenId", journal.required(key))
            put("transactionId", journal.required("issue${key.replaceFirstChar { it.uppercase() }}TransactionId"))
            put("amount", amount)
        }
        output.resolve("test-rsn.json").writeText(assetEntry("testRsn", 8).toString())
        output.resolve("assets.json").writeText(buildJsonObject {
            put("RosenPoolTestNFT", assetEntry("poolNft", 1))
            put("RosenDisputeToken", assetEntry("disputeToken", 100_000_000))
            put("RosenOperatorToken", assetEntry("operatorToken", 8))
        }.toString())
        output.resolve("action-assets.json").writeText(buildJsonObject {
            ACTION_NAMES.forEach { action -> put(action, assetEntry("action:$action", 1)) }
        }.toString())
        output.resolve("vault-assets.json").writeText(buildJsonObject {
            put("collateral", buildJsonObject {
                put("tokenId", USDT_NONPAYMENT_TESTUSD_TOKEN)
                put("amount", USDT_NONPAYMENT_VAULT_TESTUSD_RAW)
            })
            put("vaultNft", assetEntry("vaultNft", 1))
            put("dealToken", assetEntry("dealToken", 2))
        }.toString())
        println(poolNft)
    }

    private fun requests() {
        writeLiveDeploymentRequests(output.resolve("assets.json"), fundingAddress, timing)
        writeVaultLiveDeployment(output, fundingAddress, timing)
        output.resolve("timing.json").writeText(Json.encodeToJsonElement(timing).toString())
        println(manifest.poolScriptHash)
    }

    private suspend fun genesis() {
        sendWalletRequest("poolGenesis", Json.parseToJsonElement(output.resolve("pool-genesis.json").readText()).jsonObject)
        val actions = Json.parseToJsonElement(output.resolve("action-genesis.json").readText()).jsonObject
        actions.forEach { (nft, request) -> sendWalletRequest(nft, request.jsonObject) }
        println(journal.required("genesis:poolGenesis"))
    }

    private suspend fun admissions() {
        val currentTracker = basis.tracker()
        val currentAction = basis.action(manifest.admitOperatorActionNft)
        val stateFile = output.resolve("admission-state.json")
        val previousState = if (stateFile.exists()) Json.parseToJsonElement(stateFile.readText()).jsonObject else JsonObject(emptyMap())
        stateFile.writeText(JsonObject(previousState + mapOf(
            "trackerId" to JsonPrimitive(currentTracker.id),
            "admitActionId" to JsonPrimitive(currentAction.id),
        )).toString())
        val formedCount = currentTracker.longs(6)[0].toInt()
        operatorAddresses.drop(formedCount).forEachIndexed { offset, address ->
            val index = formedCount + offset
            admissionDeploy(index, address, node, output, timing)
            val admission = Json.parseToJsonElement(stateFile.readText()).jsonObject
            confirmedOutputByToken(poolNft, admission.getValue("transactionId").jsonPrimitive.content)
        }
        val admission = Json.parseToJsonElement(output.resolve("admission-state.json").readText()).jsonObject
        journal.update("trackerId", admission.getValue("trackerId").jsonPrimitive.content)
        val tracker = basis.tracker()
        require(tracker.longs(6) == listOf(8L, 5L, RosenContractTiming.VOTING_PERIOD, 1L, 10_000_000L))
        require(tracker.byteLists(4).size == 8 && tracker.byteLists(4).all { it.size == 33 })
        require(tracker.tokens.none { it.id == tracker.byteLists(9)[0].toHex() })
        val permits = node.getJson("/blockchain/box/unspent/byTokenId/${manifest.rsnTokenId}?limit=100").jsonArray
            .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .filter { it.scriptHash == manifest.permitScriptHash && it.bytes(5).contentEquals(poolNft.hexToBytes()) }
        require(permits.size == 8)
        output.resolve("formation.json").writeText(buildJsonObject {
            put("poolNftId", poolNft)
            put("trackerBoxId", tracker.id)
            put("formedCount", 8)
            put("quorum", 5)
            put("votingPeriod", RosenContractTiming.VOTING_PERIOD)
            put("permitCount", permits.size)
        }.toString())
        journal.update("formationComplete", "true")
        println(tracker.id)
    }

    private suspend fun vault() {
        val txid = sendWalletRequest("vaultGenesis", Json.parseToJsonElement(output.resolve("vault-genesis.json").readText()).jsonObject)
        recordVault(txid)
        println(txid)
    }

    private suspend fun preflight() {
        val tracker = basis.tracker()
        val vault = basis.vault()
        val action = basis.action(manifest.noDealMergeActionNft)
        require(tracker.longs(6) == listOf(8L, 5L, RosenContractTiming.VOTING_PERIOD, 1L, 10_000_000L))
        require(tracker.byteLists(4).all { it.size == 33 })
        require(vault.long(6) == -1L && vault.longs(8) == listOf(0L, 0L))
        require(vault.value == 20_000_000L && vault.token(1).amount == USDT_NONPAYMENT_VAULT_TESTUSD_RAW && vault.token(2).amount == 2L)
        require(vault.token(1).id == USDT_NONPAYMENT_TESTUSD_TOKEN)
        require(action.scriptHash == manifest.actionScripts.getValue(manifest.noDealMergeActionNft))
        val dealBoxes = node.getJson("/blockchain/box/unspent/byTokenId/${basis.dealToken}?limit=100").jsonArray
        require(dealBoxes.size == 1 && dealBoxes.single().jsonObject.getValue("boxId").jsonPrimitive.content == vault.id)
        journal.update("initialVaultNanoErg", vault.value)
        journal.update("initialVaultCollateralRaw", vault.token(1).amount)
        journal.update("initialVaultBoxId", vault.id)
        output.resolve("preflight.json").writeText(buildJsonObject {
            put("network", "mainnet")
            put("poolNftId", poolNft)
            put("trackerBoxId", tracker.id)
            put("vaultBoxId", vault.id)
            put("noDealActionBoxId", action.id)
            put("timing", Json.encodeToJsonElement(timing))
            put("usdtContract", ETHEREUM_USDT_CONTRACT)
            put("usdtAssetId", ETHEREUM_USDT_ASSET_ID)
            put("testUsdTokenId", USDT_NONPAYMENT_TESTUSD_TOKEN)
            put("allPassed", true)
        }.toString())
        println(vault.id)
    }

    private suspend fun commit() {
        journal.optional("usdt-commitTransactionId")?.let { txid ->
            recordCommit(waitErgo(txid, 1))
            println(txid)
            return
        }
        val terms = terms()
        val vault = basis.vault()
        val tracker = basis.tracker()
        val ownerPublicKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
        require(vault.group(4).contentEquals(ownerPublicKey))
        operatorAddresses.take(5).forEachIndexed { index, address ->
            val publicKey = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
            require(tracker.byteLists(4)[index].contentEquals(publicKey))
        }
        val helper = SigmaBridge.avlEmptyInsertOnly()
        helper.insert(ByteBuffer.allocate(8).putLong(1).array(), terms.dealId)
        val proof = helper.proof()
        val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
        val verifier = SigmaBridge.avlVerifier(vault.tree(5), proof, 8, -1)
        require(SigmaBridge.avlInsert(verifier, ByteBuffer.allocate(8).putLong(1).array(), terms.dealId))
        require(SigmaBridge.avlVerifierDigest(verifier).contentEquals(updatedTree))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        val serviceSignature = RosenSchnorr.sign(basis.secret(fundingAddress), RosenProtocol.serviceMessage(terms.encode()))
        val quorum = basis.quorum(RosenProtocol.preDealMessage(poolNft.hexToBytes(), terms.dealId))
        val transaction = RosenTransactionFactory.commit(
            indexer, terms, serviceSignature, quorum, updatedTree, proof, "usdt-commit",
            maxOf(currentHeight() + 1, vault.creationHeight),
        )
        val funding = basis.funding()
        val signed = basis.execute(
            "usdt-commit", transaction, funding, appendFunding = true,
            types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7))), verificationTree = contracts.vaultTree,
            beforeBroadcast = { journal.update("usdt-commitTransactionId", it.getValue("id").jsonPrimitive.content) },
        )
        val txid = signed.getValue("id").jsonPrimitive.content
        recordCommit(waitErgo(txid, 1))
        println(txid)
    }

    private suspend fun awaitTimeout() {
        val deal = basis.deal()
        val commitHeight = deal.longs(7)[2]
        require(deal.longs(7)[3] == 0L && deal.longs(7)[6] == 0L)
        val prematureHeight = commitHeight + RosenContractTiming.SOURCE_TIMEOUT
        val premature = noDealTransaction(prematureHeight.toInt())
        val prematureResult = verifyNoDeal(premature.first, premature.second)
        require(prematureResult != "OK") { "NoDealMerge unexpectedly passed at Commit+${RosenContractTiming.SOURCE_TIMEOUT}: $prematureResult" }
        journal.update("prematureCheckHeight", prematureHeight)
        journal.update("prematureVerification", prematureResult)
        while (currentHeight() <= prematureHeight) {
            delay(10_000)
        }
        journal.update("refundEligibleHeight", prematureHeight + 1)
        println(prematureHeight + 1)
    }

    private suspend fun refund() {
        journal.optional("usdt-refundTransactionId")?.let { txid ->
            recordRefund(waitErgo(txid, 1))
            println(txid)
            return
        }
        val deal = basis.deal()
        val eligibleHeight = deal.longs(7)[2] + RosenContractTiming.SOURCE_TIMEOUT + 1
        while (currentHeight() < eligibleHeight) delay(10_000)
        val (transaction, funding) = noDealTransaction(maxOf(currentHeight() + 1, deal.creationHeight))
        require(verifyNoDeal(transaction, funding) == "OK")
        val signed = basis.execute(
            "usdt-refund", transaction, funding, appendFunding = false,
            types = noDealTypes(),
            beforeBroadcast = { journal.update("usdt-refundTransactionId", it.getValue("id").jsonPrimitive.content) },
        )
        val txid = signed.getValue("id").jsonPrimitive.content
        recordRefund(waitErgo(txid, 1))
        println(txid)
    }

    private suspend fun verify() {
        val commitTxid = journal.required("usdt-commitTransactionId")
        val refundTxid = journal.required("usdt-refundTransactionId")
        val vault = basis.vault()
        val terms = terms()
        require(vault.value == journal.required("initialVaultNanoErg").toLong())
        require(vault.token(1).amount == journal.required("initialVaultCollateralRaw").toLong())
        require(vault.token(2).amount == 2L)
        require(vault.longs(8)[0] == 0L && vault.long(6) == 0L)
        require(vault.tree(5).toHex() == journal.required("postCommitVaultTree"))
        require(vault.bytes(9).contentEquals(poolNft.hexToBytes()))
        val dealBoxes = node.getJson("/blockchain/box/unspent/byTokenId/${basis.dealToken}?limit=100").jsonArray
        require(dealBoxes.size == 1 && dealBoxes.single().jsonObject.getValue("boxId").jsonPrimitive.content == vault.id)
        val spentDeal = node.boxById(journal.required("dealBoxId"))
        require(spentDeal["spentTransactionId"]?.jsonPrimitive?.contentOrNull != null)
        val action = basis.action(manifest.noDealMergeActionNft)
        require(action.scriptHash == manifest.actionScripts.getValue(manifest.noDealMergeActionNft))
        listOf("sourcePaymentTransactionId", "sourceEventDigest", "sourceReportTransactionId", "disputeTransactionId", "ethereumTransactionId").forEach {
            require(journal.optional(it) == null) { "unexpected payment artifact $it" }
        }
        require(journal.required("prematureVerification") != "OK")
        val report = buildJsonObject {
            put("dealId", terms.dealId.toHex())
            put("sourceChain", 6)
            put("sourceAssetId", ETHEREUM_USDT_ASSET_ID)
            put("sourceAmountUsdtRaw", ETHEREUM_USDT_RAW)
            put("destinationAmountTestUsdRaw", USDT_NONPAYMENT_TESTUSD_RAW)
            put("commitTransactionId", commitTxid)
            put("commitHeight", journal.required("commitHeight").toLong())
            put("prematureCheckHeight", journal.required("prematureCheckHeight").toLong())
            put("prematureNoDealRejected", true)
            put("noDealMergeTransactionId", refundTxid)
            put("refundInclusionHeight", journal.required("refundInclusionHeight").toLong())
            put("ethereumPaymentSubmitted", false)
            put("sourceReportSubmitted", false)
            put("vaultCollateralRaw", vault.token(1).amount)
            put("vaultNanoErg", vault.value)
            put("vaultOutstanding", vault.longs(8)[0])
            put("vaultDealTokens", vault.token(2).amount)
            put("dealClosed", true)
            put("timing", Json.encodeToJsonElement(timing))
            put("allPassed", true)
        }
        output.resolve("ethereum-usdt-nonpayment-verification.json").writeText(report.toString())
        println(terms.dealId.toHex())
    }

    private suspend fun terms(): RosenDealTerms {
        journal.optional("termsHex")?.let { return RosenDealTerms.decode(it.hexToBytes(), manifest.disputeMinNanoErg) }
        if (journal.optional("userErgoAddress") == null) {
            val address = node.getJson("/wallet/deriveNextKey").jsonObject.getValue("address").jsonPrimitive.content
            journal.update("userErgoAddress", address)
        }
        val signedAt = journal.optional("signedAt")?.toLong() ?: (System.currentTimeMillis() / 1000).also {
            journal.update("signedAt", it)
        }
        val terms = ethereumUsdtNonpaymentTerms(
            journal.required("vaultNft"), poolNft, USDT_NONPAYMENT_TESTUSD_TOKEN,
            journal.required("userErgoAddress"), basis.fundingHash, signedAt, manifest.disputeMinNanoErg * 2,
        )
        journal.update("termsHex", terms.encode().toHex())
        return terms
    }

    private suspend fun noDealTransaction(height: Int): Pair<ChainTransaction, RosenBox> {
        val deal = basis.deal()
        val vault = basis.vault()
        val action = basis.action(manifest.noDealMergeActionNft)
        val indexer = RosenIndexer(manifest)
        indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        indexer.registerActionGenesis(action, manifest.noDealMergeActionNft)
        val funding = basis.funding()
        return RosenTransactionFactory.noDealMerge(indexer, deal, funding, "usdt-refund", height) to funding
    }

    private fun verifyNoDeal(transaction: ChainTransaction, funding: RosenBox): String {
        val trees = mapOf(
            basis.fundingHash to basis.fundingTree,
            RosenLiveTransactionSupport.minerFeeScriptHash to RosenLiveTransactionSupport.minerFeeTree,
        )
        val adapter = contracts.adapter(trees, setOf(basis.poolNftScriptHash()))
        require(funding.id == transaction.inputs.last().id)
        return RosenLiveTransactionSupport.verifyLocally(transaction, noDealTypes(), adapter, contracts.noDealMergeTree, 2)
    }

    private fun noDealTypes() = mapOf(
        0 to RosenContextTypes(byteVariables = setOf(0, 1)),
        1 to RosenContextTypes(byteVariables = setOf(0, 1)),
        2 to RosenContextTypes(byteVariables = setOf(0, 1)),
    )

    private suspend fun sendWalletRequest(name: String, request: JsonObject): String {
        val key = if (name == "vaultGenesis") name else "genesis:$name"
        val txid = journal.transactionId(key) {
            postWalletSend(request)
        }
        val outputToken = when (name) {
            "poolGenesis" -> poolNft
            "vaultGenesis" -> journal.required("vaultNft")
            else -> name
        }
        confirmedOutputByToken(outputToken, txid)
        if (name != "vaultGenesis") {
            synchronized(deploymentLock) {
                val file = output.resolve("deployment-transactions.json")
                val current = if (file.exists()) Json.parseToJsonElement(file.readText()).jsonObject else JsonObject(emptyMap())
                file.writeText(JsonObject(current + (name to JsonPrimitive(txid))).toString())
            }
        }
        return txid
    }

    private suspend fun postWalletSend(request: JsonObject): String {
        repeat(30) { attempt ->
            try {
                return node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
            } catch (error: java.net.NoRouteToHostException) {
                println("wallet connection retry ${attempt + 1}: ${error::class.simpleName}")
                delay(5_000)
            } catch (error: java.net.ConnectException) {
                println("wallet connection retry ${attempt + 1}: ${error::class.simpleName}")
                delay(5_000)
            }
        }
        error("timed out connecting to the Ergo wallet")
    }

    private suspend fun issueAsset(tokenKey: String, name: String, description: String, amount: Long): String {
        journal.optional(tokenKey)?.let { return it }
        val transactionKey = "issue${tokenKey.replaceFirstChar { it.uppercase() }}TransactionId"
        val txid = journal.transactionId(transactionKey) {
            val request = buildJsonObject {
                put("requests", JsonArray(listOf(buildJsonObject {
                    put("address", fundingAddress)
                    put("ergValue", 1_000_000L)
                    put("amount", amount)
                    put("name", name)
                    put("description", description)
                    put("decimals", 0)
                })))
                put("fee", 1_000_000L)
            }
            postWalletSend(request)
        }
        val transaction = waitErgo(txid)
        val tokenId = transaction.getValue("inputs").jsonArray.first().jsonObject.getValue("boxId").jsonPrimitive.content
        journal.update(tokenKey, tokenId)
        return tokenId
    }

    private suspend fun recordVault(transactionId: String) {
        val vault = confirmedOutputByToken(journal.required("vaultNft"), transactionId)
        require(vault.getValue("value").jsonPrimitive.long == 20_000_000L)
        val assets = vault.getValue("assets").jsonArray.associate {
            it.jsonObject.getValue("tokenId").jsonPrimitive.content to it.jsonObject.getValue("amount").jsonPrimitive.long
        }
        require(assets[journal.required("vaultNft")] == 1L)
        require(assets[USDT_NONPAYMENT_TESTUSD_TOKEN] == USDT_NONPAYMENT_VAULT_TESTUSD_RAW)
        require(assets[journal.required("dealToken")] == 2L)
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun recordCommit(transaction: JsonObject) {
        val vault = basis.outputsByToken(transaction, journal.required("vaultNft")).single()
        val deal = basis.outputByRegister(transaction, "R4", terms().dealId.toHex())
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
        journal.update("dealBoxId", deal.getValue("boxId").jsonPrimitive.content)
        val currentVault = basis.vault()
        val currentDeal = basis.deal()
        require(currentVault.value == 12_000_000L && currentVault.token(1).amount == 10_000L && currentVault.token(2).amount == 1L)
        require(currentVault.longs(8)[0] == 10_000L && currentDeal.longs(7)[3] == 0L)
        journal.update("commitHeight", currentDeal.longs(7)[2])
        journal.update("postCommitVaultTree", currentVault.tree(5).toHex())
    }

    private suspend fun recordRefund(transaction: JsonObject) {
        val vault = basis.outputsByToken(transaction, journal.required("vaultNft")).single()
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
        val inclusionHeight = transaction["inclusionHeight"]?.jsonPrimitive?.longOrNull
            ?: transaction["height"]?.jsonPrimitive?.longOrNull
            ?: currentHeight().toLong()
        journal.update("refundInclusionHeight", inclusionHeight)
    }

    private suspend fun confirmedOutputByToken(tokenId: String, transactionId: String): JsonObject {
        repeat(360) {
            val output = try {
                node.getJson("/blockchain/box/unspent/byTokenId/$tokenId?limit=100").jsonArray
                    .map { it.jsonObject }.singleOrNull { it["transactionId"]?.jsonPrimitive?.content == transactionId }
            } catch (_: HttpRequestTimeoutException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
            if (output != null) return output
            delay(5_000)
        }
        error("timed out waiting for output of $transactionId with token $tokenId")
    }

    private suspend fun currentHeight(): Int {
        repeat(360) {
            try {
                return node.fullHeight()
            } catch (_: HttpRequestTimeoutException) {
                delay(5_000)
            } catch (_: java.io.IOException) {
                delay(5_000)
            }
        }
        error("timed out reading Ergo height")
    }

    private suspend fun waitErgo(txid: String, confirmations: Int = 0): JsonObject {
        repeat(720) {
            val transaction = try {
                node.transactionById(txid)
            } catch (_: HttpRequestTimeoutException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
            val confirmed = transaction?.get("numConfirmations")?.jsonPrimitive?.longOrNull?.let { it >= confirmations } == true
            if (transaction != null && confirmed) return transaction
            delay(5_000)
        }
        error("timed out waiting for Ergo transaction $txid")
    }

    companion object {
        private val ACTION_NAMES = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
    }
}

fun main(args: Array<String>) = runBlocking {
    require(args.size == 5) {
        "usage: RosenEthereumUsdtNonpaymentDeploy <stage> <node-url> <api-key> <output-directory> <previous-pool-directory>"
    }
    val output = File(args[3]).absoluteFile
    output.mkdirs()
    val previous = File(args[4]).absoluteFile
    val operatorsFile = output.resolve("operators.json")
    if (!operatorsFile.exists()) previous.resolve("operators.json").copyTo(operatorsFile)
    val operators = Json.parseToJsonElement(operatorsFile.readText()).jsonArray.map {
        it.jsonObject.getValue("address").jsonPrimitive.content
    }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val node = RosenErgoNode(args[1], args[2])
    try {
        EthereumUsdtNonpaymentDriver(output, node, RosenNodeChainGateway(node), fundingAddress, operators).execute(args[0])
    } finally {
        node.close()
    }
}
