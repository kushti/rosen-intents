package p2pgate.rosen.operator

import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.ConstValue
import p2pgate.contracts.ContractCompiler
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.QuorumStamp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class BasisDriver(
    val output: File,
    val node: RosenErgoNode,
    val chain: RosenNodeChainGateway,
    val manifest: DeploymentManifest,
    val contracts: RosenRuntimeContracts,
    val fundingAddress: String,
    val operatorAddresses: List<String>,
) {
    val poolNft = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val vaultNft = Json.parseToJsonElement(output.resolve("vault-assets.json").readText()).jsonObject.getValue("vaultNft").jsonObject.getValue("tokenId").jsonPrimitive.content
    val dealToken = Json.parseToJsonElement(output.resolve("vault-assets.json").readText()).jsonObject.getValue("dealToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val fundingTree = Address.create(fundingAddress).ergoAddress.script()
    val fundingHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()

    fun state(): MutableMap<String, JsonElement> = output.resolve("basis-state.json").let { file ->
        if (file.exists()) Json.parseToJsonElement(file.readText()).jsonObject.toMutableMap() else mutableMapOf()
    }

    fun updateState(values: Map<String, JsonElement>) {
        val updated = state() + values
        output.resolve("basis-state.json").writeText(JsonObject(updated).toString())
    }

    fun stateId(name: String): String = state().getValue(name).jsonPrimitive.content

    suspend fun box(id: String): Pair<RosenBox, JsonObject> {
        repeat(60) {
            try {
                val json = node.utxoBoxById(id)
                return chain.parseBox(json, id) to json
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
                kotlinx.coroutines.delay(2_000)
            } catch (_: java.io.IOException) {
                kotlinx.coroutines.delay(2_000)
            }
        }
        error("timed out loading box $id")
    }

    suspend fun action(nft: String): RosenBox {
        val boxes = node.getJson("/blockchain/box/unspent/byTokenId/$nft?limit=100").jsonArray
        return boxes.map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .single { it.scriptHash == manifest.actionScripts.getValue(nft) }
    }

    suspend fun tracker(): RosenBox {
        val current = state()["trackerId"]?.jsonPrimitive?.content
        if (current != null) return box(current).first
        val boxes = node.getJson("/blockchain/box/unspent/byTokenId/$poolNft?limit=100").jsonArray
        return boxes.map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .single { it.scriptHash == poolNftScriptHash() }
    }

    suspend fun vault(): RosenBox = box(stateId("vaultBoxId")).first
    suspend fun deal(): RosenBox = box(stateId("dealBoxId")).first
    suspend fun dispute(): RosenBox {
        val terms = RosenDealTerms.decode(stateId("termsHex").hexToBytes(), manifest.disputeMinNanoErg, manifest.minimumPayoutAmount)
        val boxes = node.getJson("/blockchain/box/unspent/byTokenId/$disputeToken?limit=100").jsonArray
        return boxes.map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .single { it.scriptHash == manifest.disputeScriptHash && it.byteLists(7)[1].contentEquals(terms.dealId) }
    }

    suspend fun funding(): RosenBox = funding(fundingAddress)

    suspend fun funding(address: String): RosenBox {
        val tree = Address.create(address).ergoAddress.script()
        val candidates = node.unconfirmedOutputsByErgoTree(tree.bytes().toHex())
            .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") } +
            node.unspentByAddress(address).map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
        return candidates.firstOrNull { it.value >= 1_000_000L && node.unconfirmedInputByBoxId(it.id) == null }
            ?: error("no free basis funding box")
    }

    suspend fun funding(address: String, tokenId: String, amount: Long): RosenBox {
        val tree = Address.create(address).ergoAddress.script()
        val candidates = node.unconfirmedOutputsByErgoTree(tree.bytes().toHex())
            .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") } +
            node.unspentByAddress(address).map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
        return candidates.firstOrNull { box ->
            box.value >= 1_000_000L && box.tokens.any { it.id == tokenId && it.amount >= amount } &&
                node.unconfirmedInputByBoxId(box.id) == null
        } ?: error("no free basis funding box with token $tokenId")
    }

    suspend fun confirmedFunding(address: String, tokenId: String, amount: Long): RosenBox {
        repeat(60) {
            try {
                val candidates = node.unspentByAddress(address).map {
                    chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "")
                }
                return candidates.firstOrNull { box ->
                    box.value >= 1_000_000L && box.tokens.any { it.id == tokenId && it.amount >= amount }
                } ?: error("no free confirmed funding box with token $tokenId")
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
                kotlinx.coroutines.delay(2_000)
            } catch (_: java.io.IOException) {
                kotlinx.coroutines.delay(2_000)
            }
        }
        error("timed out loading confirmed funding with token $tokenId")
    }

    suspend fun secret(address: String): BigInteger {
        val response = node.postJson("/wallet/getPrivateKey", JsonObject(mapOf("address" to JsonPrimitive(address))))
        return BigInteger(response.jsonPrimitive.content, 16)
    }

    suspend fun quorum(message: ByteArray): QuorumStamp {
        val signatures = operatorAddresses.take(5).map { address ->
            val signature = RosenSchnorr.sign(secret(address), message)
            val publicKey = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
            require(RosenSchnorr.verify(publicKey, message, signature)) { "operator signature does not match address" }
            signature
        }
        return QuorumStamp(ByteArray(5) { it.toByte() }, signatures)
    }

    suspend fun execute(
        stage: String,
        transaction: ChainTransaction,
        funding: RosenBox,
        appendFunding: Boolean,
        fundedOutputsNanoErg: Long = 0L,
        fundedTokens: List<RosenToken> = emptyList(),
        types: Map<Int, RosenContextTypes>,
        verificationTree: sigma.ast.ErgoTree? = null,
        feeAddress: String = fundingAddress,
        signingAddresses: List<String> = listOf(feeAddress),
        signingSecrets: List<BigInteger>? = null,
        useWalletSigner: Boolean = false,
        additionalFunding: List<RosenBox> = emptyList(),
        additionalTrees: Map<String, sigma.ast.ErgoTree> = emptyMap(),
        beforeBroadcast: (JsonObject) -> Unit = {},
    ): JsonObject {
        val fundingInputs = listOf(funding) + additionalFunding
        require(fundingInputs.map { it.id }.distinct().size == fundingInputs.size) { "duplicate basis funding input" }
        val withFunding = if (appendFunding) transaction.copy(inputs = transaction.inputs + fundingInputs) else transaction
        val feeTree = Address.create(feeAddress).ergoAddress.script()
        val feeHash = SigmaBridge.blake2b256(feeTree.bytes()).toHex()
        val height = withFunding.height
        require(height >= withFunding.inputs.maxOf { it.creationHeight }) { "transaction height is below an input creation height" }
        val changeValue = fundingInputs.sumOf { it.value } - fundedOutputsNanoErg - 1_000_000L
        require(changeValue >= 0) { "insufficient basis funding" }
        val inputTokens = fundingInputs.flatMap { it.tokens }.groupBy { it.id }.map { (id, tokens) ->
            RosenToken(id, tokens.sumOf { it.amount })
        }
        val change = if (changeValue > 0) listOf(funding.copy(
            id = "$stage:change",
            value = changeValue,
            creationHeight = height,
            tokens = inputTokens.map { token ->
                val funded = fundedTokens.firstOrNull { it.id == token.id }?.amount ?: 0L
                require(token.amount >= funded) { "insufficient ${token.id} in funding inputs" }
                token.copy(amount = token.amount - funded)
            }.filter { it.amount > 0 },
        )) else emptyList()
        val complete = withFunding.copy(
            id = stage,
            outputs = withFunding.outputs + change + RosenLiveTransactionSupport.minerFeeBox(stage, height),
        )
        val deployedTrees = mapOf(
            fundingHash to fundingTree,
            feeHash to feeTree,
            RosenLiveTransactionSupport.minerFeeScriptHash to RosenLiveTransactionSupport.minerFeeTree,
        ) + additionalTrees
        val trees = contracts.trees(deployedTrees)
        val adapter = contracts.adapter(deployedTrees, setOf(poolNftScriptHash()))
        if (verificationTree != null) {
            val verification = RosenLiveTransactionSupport.verifyLocally(complete, types, adapter, verificationTree, 0)
            val details = if (verificationTree == contracts.dealTree) sourceVerificationDetails(complete, types, adapter) else commitVerificationDetails(complete, types, adapter)
            require(verification == "OK") { "local $stage verification failed: $verification; failing predicates: $details" }
        }
        val request = RosenLiveTransactionSupport.signingRequest(
            complete, types, adapter, trees, Address.create(feeAddress), NetworkType.MAINNET,
        )
        output.resolve("$stage-signing-request.json").writeText(request.toString())
        val signed = if (useWalletSigner) {
            node.postJson("/wallet/transaction/sign", request).jsonObject
        } else {
            RosenLiveTransactionSupport.signLocally(
                complete, types, adapter, trees, Address.create(feeAddress), NetworkType.MAINNET,
                signingSecrets ?: signingAddresses.map { secret(it) },
            )
        }
        output.resolve("$stage-signed.json").writeText(signed.toString())
        beforeBroadcast(signed)
        val txid = node.postJson("/transactions", signed).jsonPrimitive.content
        updateState(mapOf("${stage}TransactionId" to JsonPrimitive(txid)))
        return signed
    }

    fun commitVerificationDetails(transaction: ChainTransaction, types: Map<Int, RosenContextTypes>, adapter: RosenAppkitAdapter): String {
        val source = ContractCompiler.loadSource("rosen_vault.es")
        val constants = mapOf(
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.dealTree.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.disputeTree.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.poolTree.bytes())),
            "DEAL_MIN_NANOERG" to ConstValue.LongNum(manifest.dealMinNanoErg),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
            "SETTLEMENT_RESERVE" to ConstValue.LongNum(manifest.settlementReserve),
            "VAULT_MIN_NANOERG" to ConstValue.LongNum(manifest.vaultMinNanoErg),
            "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
            "MIN_PAYOUT_AMOUNT" to ConstValue.Raw("${manifest.minimumPayoutAmount}L"),
            "UI_RECIPIENT_HASH" to ConstValue.Bytes(manifest.uiRecipientHash),
        ) + manifest.timing.compilerConstants()
        val expression = "sigmaProp(termsValid && trackersValid && serviceValid && stampValid &&\n      operating && quotaValid && ergValid && vaultOutValid && dealOutValid)"
        val predicates = listOf("termsValid", "trackersValid", "serviceValid", "stampValid", "operating", "quotaValid", "ergValid", "vaultOutValid", "dealOutValid")
        return predicates.filter { predicate ->
            val tree = ContractCompiler.compileV6(source.replace(expression, "sigmaProp($predicate)"), constants)
            RosenLiveTransactionSupport.verifyLocally(transaction, types, adapter, tree, 0) != "OK"
        }.joinToString(",")
    }

    fun sourceVerificationDetails(transaction: ChainTransaction, types: Map<Int, RosenContextTypes>, adapter: RosenAppkitAdapter): String {
        val source = ContractCompiler.loadSource("rosen_deal_source_report.es")
        val constants = mapOf(
            "SOURCE_REPORT_ACTION_NFT" to ConstValue.Bytes(manifest.sourceReportActionNft.hexToBytes()),
            "DEAL_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.dealTree.bytes())),
            "DISPUTE_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.disputeTree.bytes())),
            "TRACKER_SCRIPT_HASH" to ConstValue.Bytes(SigmaBridge.blake2b256(contracts.poolTree.bytes())),
            "DISPUTE_MIN_NANOERG" to ConstValue.LongNum(manifest.disputeMinNanoErg),
            "FEE_OUTPUT_NANOERG" to ConstValue.LongNum(manifest.feeOutputNanoErg),
            "UI_FEE_BPS" to ConstValue.LongNum(manifest.uiFeeBps),
        )
        val expression = "sigmaProp(\n    actionInputValid && counterpartsValid && dealNumbers(3) == 0L &&\n    (reportForm == 0 || reportForm == 1) && directValid && disputeValid && dealOutValid\n  )"
        val predicates = listOf("actionInputValid", "counterpartsValid", "directValid", "disputeValid", "dealOutValid")
        return predicates.filter { predicate ->
            val tree = ContractCompiler.compileV6(source.replace(expression, "sigmaProp($predicate)"), constants)
            RosenLiveTransactionSupport.verifyLocally(transaction, types, adapter, tree, 0) != "OK"
        }.joinToString(",")
    }

    fun verifyDissolution(transaction: JsonObject, tracker: RosenBox, permits: List<RosenBox>) {
        val outputs = transaction.getValue("outputs").jsonArray.map { it.jsonObject }
        require(outputs.size >= 10) { "dissolution has too few outputs" }
        val burnedIds = setOf(tracker.token(0).id) + tracker.byteLists(9).map { it.toHex() }
        require(outputs.all { output ->
            output["assets"]?.jsonArray.orEmpty().none { token -> token.jsonObject.getValue("tokenId").jsonPrimitive.content in burnedIds }
        }) { "dissolution preserved a burned protocol token" }

        permits.forEachIndexed { index, permit ->
            val output = outputs[index]
            val expectedTree = SigmaBridge.p2pkTree(tracker.byteLists(4)[index])
            val actualTree = output.getValue("ergoTree").jsonPrimitive.content.hexToBytes()
            require(SigmaBridge.blake2b256(actualTree).contentEquals(SigmaBridge.blake2b256(expectedTree.bytes()))) {
                "wrong dissolution refund recipient $index"
            }
            require(output.getValue("value").jsonPrimitive.long == permit.value) { "wrong dissolution refund ERG $index" }
            val assets = output["assets"]?.jsonArray.orEmpty()
            require(assets.size == 1 && assets[0].jsonObject.getValue("tokenId").jsonPrimitive.content == permit.token(1).id &&
                assets[0].jsonObject.getValue("amount").jsonPrimitive.long == permit.token(1).amount) { "wrong dissolution refund stake $index" }
        }

        val residual = outputs[8]
        require(SigmaBridge.blake2b256(residual.getValue("ergoTree").jsonPrimitive.content.hexToBytes()).contentEquals(tracker.bytes(7))) {
            "wrong dissolution residual recipient"
        }
        require(residual.getValue("value").jsonPrimitive.long == tracker.value && residual["assets"]?.jsonArray.orEmpty().isEmpty()) {
            "wrong dissolution residual output"
        }

        val actionNft = manifest.dissolveActionNft
        val action = outputs[9]
        val actionAssets = action["assets"]?.jsonArray.orEmpty()
        require(SigmaBridge.blake2b256(action.getValue("ergoTree").jsonPrimitive.content.hexToBytes()).toHex() == manifest.actionScripts.getValue(actionNft) &&
            actionAssets.size == 1 && actionAssets[0].jsonObject.getValue("tokenId").jsonPrimitive.content == actionNft &&
            actionAssets[0].jsonObject.getValue("amount").jsonPrimitive.long == 1L && outputsByToken(transaction, actionNft).size == 1) {
            "dissolution did not recreate the dissolve action"
        }
    }

    fun poolNftScriptHash(): String = manifest.poolScriptHash

    fun outputsByToken(transaction: JsonObject, tokenId: String): List<JsonObject> = transaction.getValue("outputs").jsonArray.filter {
        it.jsonObject["assets"]?.jsonArray.orEmpty().any { asset -> asset.jsonObject["tokenId"]?.jsonPrimitive?.content == tokenId }
    }.map(JsonElement::jsonObject)

    fun outputByRegister(transaction: JsonObject, register: String, expectedHex: String): JsonObject = transaction.getValue("outputs").jsonArray.single {
        it.jsonObject["additionalRegisters"]?.jsonObject?.get(register)?.jsonPrimitive?.content?.endsWith(expectedHex) == true
    }.jsonObject
}

fun main(args: Array<String>) = runBlocking {
    require(args.size in 4..5) { "usage: RosenBasisDeploy <stage> <node-url> <api-key> <output-directory> [vote-index]" }
    val stage = args[0]
    val output = File(args[3]).absoluteFile
    val node = RosenErgoNode(args[1], args[2])
    val chain = RosenNodeChainGateway(node)
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val operators = Json.parseToJsonElement(output.resolve("operators.json").readText()).jsonArray.map { it.jsonObject.getValue("address").jsonPrimitive.content }
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val driver = BasisDriver(output, node, chain, manifest, contracts, fundingAddress, operators)

    when {
        stage == "commit" -> {
            val vault = driver.vault()
            val tracker = driver.tracker()
            val ownerPublicKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
            require(vault.group(4).contentEquals(ownerPublicKey)) { "vault owner key differs from funding address" }
            operators.take(5).forEachIndexed { index, address ->
                val publicKey = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
                require(tracker.byteLists(4)[index].contentEquals(publicKey)) { "tracker key $index differs from signing address" }
            }
            val terms = RosenDealTerms(
                vaultId = vault.token(0).id.hexToBytes(), nonce = 0, sourceChain = 1, sourceAsset = ByteArray(32) { 1 },
                sourceAddress = ByteArray(32) { 2 }, serviceDepositAddress = ByteArray(32) { 3 }, backupRecipientHash = driver.fundingHash.hexToBytes(),
                sourceAmount = 100_000, destinationChain = 2, destinationAsset = ByteArray(32) { 4 }, receivingAddress = ByteArray(32) { 5 },
                minimumReceiveAmount = 95_000, signedAt = 100, sourcePoolId = poolNft.hexToBytes(), destinationPoolId = poolNft.hexToBytes(),
                payoutAmount = 10_000, maxDisputeNanoErg = manifest.disputeMinNanoErg * 2,
            )
            val helper = SigmaBridge.avlEmptyInsertOnly()
            helper.insert(ByteBuffer.allocate(8).putLong(1).array(), terms.dealId)
            val proof = helper.proof()
            val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
            val avlVerifier = SigmaBridge.avlVerifier(vault.tree(5), proof, 8, -1)
            require(SigmaBridge.avlInsert(avlVerifier, ByteBuffer.allocate(8).putLong(1).array(), terms.dealId)) { "vault AVL proof does not match on-chain tree" }
            require(SigmaBridge.avlVerifierDigest(avlVerifier).contentEquals(updatedTree)) { "vault AVL digest mismatch" }
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.vaults[vault.token(0).id] = TrackedVault(vault)
            val serviceSignature = RosenSchnorr.sign(driver.secret(fundingAddress), RosenProtocol.serviceMessage(terms.encode()))
            require(RosenSchnorr.verify(ownerPublicKey, RosenProtocol.serviceMessage(terms.encode()), serviceSignature)) { "vault owner signature does not match address" }
            val quorum = driver.quorum(RosenProtocol.preDealMessage(poolNft.hexToBytes(), terms.dealId))
            val transaction = RosenTransactionFactory.commit(indexer, terms, serviceSignature, quorum, updatedTree, proof, "basis-commit", maxOf(node.fullHeight() + 1, vault.creationHeight))
            val funding = driver.funding()
            val mempool = driver.execute("basis-commit", transaction, funding, appendFunding = true, types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7))), verificationTree = contracts.vaultTree)
            val newVault = driver.outputsByToken(mempool, vault.token(0).id).single()
            val newDeal = driver.outputByRegister(mempool, "R4", terms.dealId.toHex())
            driver.updateState(mapOf(
                "vaultBoxId" to JsonPrimitive(newVault.getValue("boxId").jsonPrimitive.content),
                "dealBoxId" to JsonPrimitive(newDeal.getValue("boxId").jsonPrimitive.content),
                "termsHex" to JsonPrimitive(terms.encode().toHex()),
                "eventDigest" to JsonPrimitive(Blake2b256.digest("basis-v5-monero-testnet-event".encodeToByteArray()).toHex()),
            ))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "source" -> {
            val deal = driver.deal()
            val tracker = driver.tracker()
            val action = driver.action(manifest.sourceReportActionNft)
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
            indexer.registerActionGenesis(action, manifest.sourceReportActionNft)
            val digest = driver.stateId("eventDigest").hexToBytes()
            val reportHeight = node.fullHeight().toLong()
            val quorum = driver.quorum(RosenProtocol.paymentMessage(poolNft.hexToBytes(), deal.bytes(4), 0, digest, reportHeight))
            val funding = driver.funding()
            val transaction = RosenTransactionFactory.sourceReport(indexer, deal, funding, digest, reportHeight, quorum, "basis-source", maxOf(node.fullHeight() + 1, deal.creationHeight))
            val sourceTypes = mapOf(
                0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
                2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            )
            val mempool = driver.execute("basis-source", transaction, funding, appendFunding = false, types = sourceTypes, verificationTree = contracts.dealTree)
            val newDeal = driver.outputByRegister(mempool, "R4", deal.bytes(4).toHex())
            val newAction = driver.outputsByToken(mempool, manifest.sourceReportActionNft).single()
            driver.updateState(mapOf(
                "dealBoxId" to JsonPrimitive(newDeal.getValue("boxId").jsonPrimitive.content),
                "sourceActionId" to JsonPrimitive(newAction.getValue("boxId").jsonPrimitive.content),
                "reportHeight" to JsonPrimitive(reportHeight),
            ))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "open" -> {
            val deal = driver.deal()
            val tracker = driver.tracker()
            val vault = driver.vault()
            val action = driver.action(manifest.openDisputeActionNft)
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
            indexer.vaults[vault.token(0).id] = TrackedVault(vault)
            indexer.registerActionGenesis(action, manifest.openDisputeActionNft)
            val key = deal.byteLists(6)[0] + ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
            val helper = SigmaBridge.avlEmptyInsertOnly(40, 32)
            helper.insert(key, deal.originId())
            val proof = helper.proof()
            val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
            val funding = driver.funding()
            val transaction = RosenTransactionFactory.openDispute(indexer, deal, funding, 1, updatedTree, proof, 0, "basis-open", maxOf(node.fullHeight() + 1, deal.creationHeight))
            val mempool = driver.execute("basis-open", transaction, funding, appendFunding = false, types = mapOf(
                0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
                2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
                3 to RosenContextTypes(byteVariables = setOf(0)),
            ))
            val newDeal = driver.outputByRegister(mempool, "R4", deal.bytes(4).toHex())
            val newTracker = driver.outputsByToken(mempool, poolNft).single()
            val newDispute = driver.outputsByToken(mempool, disputeToken).single { it["additionalRegisters"]?.jsonObject?.get("R9")?.jsonPrimitive?.content == "0e00" }
            val newAction = driver.outputsByToken(mempool, manifest.openDisputeActionNft).single()
            driver.updateState(mapOf(
                "dealBoxId" to JsonPrimitive(newDeal.getValue("boxId").jsonPrimitive.content),
                "trackerId" to JsonPrimitive(newTracker.getValue("boxId").jsonPrimitive.content),
                "disputeBoxId" to JsonPrimitive(newDispute.getValue("boxId").jsonPrimitive.content),
                "openActionId" to JsonPrimitive(newAction.getValue("boxId").jsonPrimitive.content),
            ))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "vote" -> {
            val index = args.getOrNull(4)?.toInt() ?: error("vote index required")
            require(index in 0..4)
            val dispute = driver.dispute()
            val tracker = driver.tracker()
            val permitBoxes = node.getJson("/blockchain/box/unspent/byTokenId/$testRsn?limit=100").jsonArray
            val permit = permitBoxes.map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
                .single { it.scriptHash == manifest.permitScriptHash && it.long(6) == index.toLong() && it.bytes(5).contentEquals(poolNft.hexToBytes()) }
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.disputes[dispute.byteLists(7)[1].toHex()] = TrackedDispute(dispute)
            val digest = driver.stateId("eventDigest").hexToBytes()
            val funding = driver.funding()
            val transaction = RosenTransactionFactory.vote(indexer, dispute, permit, digest, "basis-vote-$index", maxOf(node.fullHeight() + 1, dispute.creationHeight))
            val mempool = driver.execute("basis-vote-$index", transaction, funding, appendFunding = true, types = mapOf(
                0 to RosenContextTypes(byteVariables = setOf(0, 1)),
                1 to RosenContextTypes(byteVariables = setOf(0)),
            ), signingAddresses = listOf(fundingAddress, operators[index]))
            val newDispute = driver.outputsByToken(mempool, disputeToken).single()
            driver.updateState(mapOf("disputeBoxId" to JsonPrimitive(newDispute.getValue("boxId").jsonPrimitive.content)))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "finalize" -> {
            val dispute = driver.dispute()
            val tracker = driver.tracker()
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.disputes[dispute.byteLists(7)[1].toHex()] = TrackedDispute(dispute)
            val digest = driver.stateId("eventDigest").hexToBytes()
            val funding = driver.funding()
            val transaction = RosenTransactionFactory.finalizeDispute(indexer, dispute, digest, "basis-finalize", maxOf(node.fullHeight() + 1, dispute.creationHeight))
            val mempool = driver.execute("basis-finalize", transaction, funding, appendFunding = true, types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0))))
            val newDispute = driver.outputsByToken(mempool, disputeToken).single()
            driver.updateState(mapOf("disputeBoxId" to JsonPrimitive(newDispute.getValue("boxId").jsonPrimitive.content)))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "merge" -> {
            val deal = driver.deal()
            val dispute = driver.dispute()
            val tracker = driver.tracker()
            val vault = driver.vault()
            val action = driver.action(manifest.serviceMergeActionNft)
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
            indexer.disputes[dispute.byteLists(7)[1].toHex()] = TrackedDispute(dispute)
            indexer.vaults[vault.token(0).id] = TrackedVault(vault)
            indexer.registerActionGenesis(action, manifest.serviceMergeActionNft)
            val funding = driver.funding()
            val transaction = RosenTransactionFactory.serviceMergeDispute(indexer, deal, dispute, funding, "basis-merge", maxOf(node.fullHeight() + 1, deal.creationHeight))
            val mempool = driver.execute("basis-merge", transaction, funding, appendFunding = false, types = mapOf(
                0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
                1 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
                2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
                3 to RosenContextTypes(byteVariables = setOf(0, 1)),
                4 to RosenContextTypes(byteVariables = setOf(0, 1)),
            ))
            val newVault = driver.outputsByToken(mempool, vault.token(0).id).single()
            val newTracker = driver.outputsByToken(mempool, poolNft).single()
            val newAction = driver.outputsByToken(mempool, manifest.serviceMergeActionNft).single()
            driver.updateState(mapOf(
                "vaultBoxId" to JsonPrimitive(newVault.getValue("boxId").jsonPrimitive.content),
                "trackerId" to JsonPrimitive(newTracker.getValue("boxId").jsonPrimitive.content),
                "mergeActionId" to JsonPrimitive(newAction.getValue("boxId").jsonPrimitive.content),
            ))
            println(mempool.getValue("id").jsonPrimitive.content)
        }
        stage == "dissolve" -> {
            val recordedId = driver.state()["basis-dissolveTransactionId"]?.jsonPrimitive?.content
            if (recordedId != null) {
                val request = OperatorStateCodec.decodeTransaction(driver.stateId("basis-dissolveRequest"))
                val signed = node.transactionById(recordedId)
                    ?: node.getJson("/transactions/unconfirmed/byTransactionId/$recordedId").jsonObject
                driver.verifyDissolution(signed, request.inputs[0], request.inputs.drop(3))
                println(recordedId)
            } else {
                val tracker = driver.tracker()
                val action = driver.action(manifest.dissolveActionNft)
                val permitBoxes = node.getJson("/blockchain/box/unspent/byTokenId/$operatorToken?limit=100").jsonArray
                    .map { chain.parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
                val permits = (0..7).map { index ->
                    permitBoxes.single {
                        it.scriptHash == manifest.permitScriptHash && it.long(6) == index.toLong() &&
                            it.bytes(5).contentEquals(poolNft.hexToBytes())
                    }
                }
                operators.forEachIndexed { index, address ->
                    val publicKey = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
                    require(tracker.byteLists(4)[index].contentEquals(publicKey)) { "tracker key $index differs from signing address" }
                }
                val indexer = RosenIndexer(manifest)
                indexer.pools[poolNft] = TrackedPool(
                    tracker, permits.mapIndexed { index, permit -> index to permit }.toMap().toMutableMap(),
                )
                indexer.registerActionGenesis(action, manifest.dissolveActionNft)
                val quorum = driver.quorum(RosenProtocol.dissolveMessage(poolNft.hexToBytes(), tracker.id.hexToBytes()))
                val funding = driver.funding()
                val height = maxOf(node.fullHeight() + 1, tracker.creationHeight, action.creationHeight, funding.creationHeight)
                val transaction = RosenTransactionFactory.dissolvePool(
                    indexer, poolNft, funding, quorum, "basis-dissolve", height,
                )
                val operatorTrees = tracker.byteLists(4).associate { key ->
                    val tree = SigmaBridge.p2pkTree(key)
                    SigmaBridge.blake2b256(tree.bytes()).toHex() to tree
                }
                require(tracker.bytes(7).toHex() == driver.fundingHash) { "dissolution residual recipient differs from funding address" }
                val signed = driver.execute(
                    "basis-dissolve", transaction, funding, appendFunding = false,
                    types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0))),
                    additionalTrees = operatorTrees,
                    beforeBroadcast = { signedTransaction ->
                        driver.updateState(mapOf(
                            "basis-dissolveTransactionId" to JsonPrimitive(signedTransaction.getValue("id").jsonPrimitive.content),
                            "basis-dissolveRequest" to JsonPrimitive(OperatorStateCodec.encodeTransaction(transaction)),
                        ))
                    },
                )
                driver.verifyDissolution(signed, tracker, permits)
                driver.updateState(mapOf(
                    "dissolvedPoolId" to JsonPrimitive(poolNft),
                ))
                println(signed.getValue("id").jsonPrimitive.content)
            }
        }
        else -> error("unknown stage $stage")
    }
    node.close()
}
