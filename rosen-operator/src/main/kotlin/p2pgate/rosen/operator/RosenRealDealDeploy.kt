package p2pgate.rosen.operator

import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import io.ktor.client.HttpClient
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.appkit.impl.ErgoTreeContract
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.Network
import p2pgate.monero.ProofMessage
import p2pgate.monero.verifier.*
import p2pgate.rosen.connector.ergo.ErgoEvidenceConnector
import p2pgate.rosen.connector.ergo.RosenNodeEvidenceRpc
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.WatchRequest as EvidenceWatchRequest
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.QuorumStamp
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

internal const val REAL_DEAL_XMR_PICONERO = 600_000_000_000L
internal const val REAL_DEAL_TESTUSD_RAW = 12_000L
internal const val REAL_DEAL_VAULT_TESTUSD_RAW = 900_000L
internal const val REAL_DEAL_SERVICE_TESTUSD_RAW = 100_000L

internal class RealDealJournal(private val file: File) {
    private fun values(): MutableMap<String, JsonElement> = if (file.exists()) {
        Json.parseToJsonElement(file.readText()).jsonObject.toMutableMap()
    } else {
        mutableMapOf()
    }

    @Synchronized
    fun optional(name: String): String? = values()[name]?.jsonPrimitive?.contentOrNull
    fun required(name: String): String = optional(name) ?: error("missing real-deal journal value $name")

    @Synchronized
    fun update(vararg entries: Pair<String, JsonElement>) {
        val updated = values().apply { putAll(entries) }
        file.parentFile.mkdirs()
        file.writeText(JsonObject(updated).toString())
    }

    fun update(name: String, value: String) = update(name to JsonPrimitive(value))
    fun update(name: String, value: Long) = update(name to JsonPrimitive(value))

    suspend fun transactionId(name: String, submit: suspend () -> String): String = optional(name) ?: submit().also {
        update(name, it)
    }
}

internal fun realExchangeTerms(
    vaultNft: String,
    poolNft: String,
    testUsdToken: String,
    userMoneroAddress: String,
    serviceMoneroAddress: String,
    userErgoAddress: String,
    backupRecipientHash: String,
    signedAt: Long,
    maxDisputeNanoErg: Long,
): RosenDealTerms {
    val vaultId = vaultNft.hexToBytes()
    val userInfo = p2pgate.monero.MoneroAddress.decodeAddress(userMoneroAddress)
    val serviceInfo = p2pgate.monero.MoneroAddress.decodeAddress(serviceMoneroAddress)
    val sourceAddress = RosenMonero.addressCommitment(userInfo, RosenMonero.AddressField.SOURCE, vaultId, 0, REAL_DEAL_XMR_PICONERO)
    val depositAddress = RosenMonero.addressCommitment(serviceInfo, RosenMonero.AddressField.SERVICE_DEPOSIT, vaultId, 0, REAL_DEAL_XMR_PICONERO)
    val proposition = Address.create(userErgoAddress).ergoAddress.script().bytes()
    val receivingAddress = ChainRecipient.commitment("ergo", 4, 2, vaultId, 0, proposition, REAL_DEAL_TESTUSD_RAW)
    return RosenDealTerms(
        vaultId = vaultId,
        nonce = 0,
        sourceChain = 1,
        sourceAsset = ByteArray(32),
        sourceAddress = sourceAddress,
        serviceDepositAddress = depositAddress,
        backupRecipientHash = backupRecipientHash.hexToBytes(),
        sourceAmount = REAL_DEAL_XMR_PICONERO,
        destinationChain = 4,
        destinationAsset = testUsdToken.hexToBytes(),
        receivingAddress = receivingAddress,
        minimumReceiveAmount = REAL_DEAL_TESTUSD_RAW,
        signedAt = signedAt,
        sourcePoolId = poolNft.hexToBytes(),
        destinationPoolId = poolNft.hexToBytes(),
        payoutAmount = REAL_DEAL_TESTUSD_RAW,
        maxDisputeNanoErg = maxDisputeNanoErg,
    )
}

private class RealDealDriver(
    private val output: File,
    private val node: RosenErgoNode,
    private val chain: RosenNodeChainGateway,
    private val daemon: HttpMoneroDaemonRpc,
    private val wallet: HttpMoneroWalletRpc,
    private val manifest: DeploymentManifest,
    private val contracts: RosenRuntimeContracts,
    private val fundingAddress: String,
    private val operatorAddresses: List<String>,
) {
    private val journal = RealDealJournal(output.resolve("basis-state.json"))
    private val basis by lazy {
        BasisDriver(output, node, chain, manifest, contracts, fundingAddress, operatorAddresses)
    }
    private val poolNft = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
        .getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content

    suspend fun execute(stage: String) {
        when (stage) {
            "setup" -> setup()
            "commit" -> commit()
            "source" -> source()
            "destination" -> destination()
            "verify" -> verify()
            else -> error("unknown real-deal stage $stage")
        }
    }

    private suspend fun setup() {
        journal.optional("vaultGenesisTransactionId")?.let { txid ->
            recordVault(txid)
            println(txid)
            return
        }
        journal.optional("vaultBoxId")?.let {
            println(journal.required("vaultGenesisTransactionId"))
            return
        }
        val testUsd = issueAsset("testUsdTokenId", "testUSD", "Valueless Rosen XMR/testUSD canary", 2, REAL_DEAL_VAULT_TESTUSD_RAW + REAL_DEAL_SERVICE_TESTUSD_RAW)
        val vaultNft = issueAsset("vaultNftId", "RosenRealVaultNFT", "Rosen real XMR/testUSD vault NFT", 0, 1)
        val dealToken = issueAsset("dealTokenId", "RosenRealDealToken", "Rosen real XMR/testUSD deal token", 0, 2)
        output.resolve("vault-assets.json").writeText(buildJsonObject {
            put("collateral", assetJournal(testUsd, journal.required("issueTestUsdTokenIdTransactionId"), REAL_DEAL_VAULT_TESTUSD_RAW))
            put("vaultNft", assetJournal(vaultNft, journal.required("issueVaultNftIdTransactionId"), 1))
            put("dealToken", assetJournal(dealToken, journal.required("issueDealTokenIdTransactionId"), 2))
        }.toString())
        val request = vaultGenesisRequest(testUsd, vaultNft, dealToken)
        output.resolve("vault-genesis.json").writeText(request.toString())
        val txid = journal.transactionId("vaultGenesisTransactionId") {
            node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
        }
        recordVault(txid)
        println(txid)
    }

    private suspend fun issueAsset(tokenKey: String, name: String, description: String, decimals: Int, amount: Long): String {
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
                    put("decimals", decimals)
                })))
                put("fee", 1_000_000L)
            }
            node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
        }
        val transaction = waitErgo(txid)
        val tokenId = transaction.getValue("inputs").jsonArray.first().jsonObject.getValue("boxId").jsonPrimitive.content
        journal.update(tokenKey, tokenId)
        return tokenId
    }

    private suspend fun commit() {
        journal.optional("real-commitTransactionId")?.let { txid ->
            recordCommit(waitErgo(txid))
            println(txid)
            return
        }
        ensureAddresses()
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
        helper.insert(ByteBuffer.allocate(8).putLong(terms.nonce + 1).array(), terms.dealId)
        val proof = helper.proof()
        val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
        val verifier = SigmaBridge.avlVerifier(vault.tree(5), proof, 8, -1)
        require(SigmaBridge.avlInsert(verifier, ByteBuffer.allocate(8).putLong(terms.nonce + 1).array(), terms.dealId))
        require(SigmaBridge.avlVerifierDigest(verifier).contentEquals(updatedTree))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        val serviceSignature = RosenSchnorr.sign(basis.secret(fundingAddress), RosenProtocol.serviceMessage(terms.encode()))
        require(RosenSchnorr.verify(ownerPublicKey, RosenProtocol.serviceMessage(terms.encode()), serviceSignature)) {
            "vault owner signature does not match address"
        }
        val quorum = basis.quorum(RosenProtocol.preDealMessage(poolNft.hexToBytes(), terms.dealId))
        val transaction = RosenTransactionFactory.commit(
            indexer, terms, serviceSignature, quorum, updatedTree, proof, "real-commit",
            maxOf(currentHeight() + 1, vault.creationHeight),
        )
        val funding = basis.funding()
        val signed = basis.execute(
            "real-commit", transaction, funding, appendFunding = true,
            types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7))), verificationTree = contracts.vaultTree,
        )
        val txid = signed.getValue("id").jsonPrimitive.content
        recordCommit(waitErgo(txid))
        println(txid)
    }

    private suspend fun source() {
        journal.optional("real-sourceTransactionId")?.let { txid ->
            recordSource(waitErgo(txid))
            println(txid)
            return
        }
        val terms = terms()
        val serviceAddress = journal.required("serviceMoneroAddress")
        val paymentTxid = journal.transactionId("sourcePaymentTransactionId") {
            wallet.transfer(serviceAddress, REAL_DEAL_XMR_PICONERO)
        }
        waitMonero(paymentTxid, 5)
        val proofFile = output.resolve("source-proof.json")
        val signature = if (proofFile.exists()) {
            Json.parseToJsonElement(proofFile.readText()).jsonObject.getValue("signature").jsonPrimitive.content
        } else {
            val message = ProofMessage.proofMessage(terms.dealId)
            wallet.getTxProof(paymentTxid, serviceAddress, message).also { proof ->
                proofFile.writeText(buildJsonObject {
                    put("txid", paymentTxid)
                    put("address", serviceAddress)
                    put("amountPiconero", REAL_DEAL_XMR_PICONERO)
                    put("message", message)
                    put("signature", proof)
                }.toString())
            }
        }
        val reportHeight = journal.optional("sourceReportHeight")?.toLong() ?: currentHeight().toLong().also {
            journal.update("sourceReportHeight", it)
        }
        val stamps = sourceStamps(terms, paymentTxid, signature, reportHeight)
        val digest = stamps.first().eventDigest.hexToBytes()
        require(stamps.all { it.eventDigest.contentEquals(digest.toHex(), ignoreCase = true) })
        journal.update("sourceEventDigest", digest.toHex())
        output.resolve("source-stamps.json").writeText(JsonArray(stamps.map { JsonPrimitive(it.signature) }).toString())

        val deal = basis.deal()
        val tracker = basis.tracker()
        val action = basis.action(manifest.sourceReportActionNft)
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
        indexer.registerActionGenesis(action, manifest.sourceReportActionNft)
        val quorum = QuorumStamp(ByteArray(5) { it.toByte() }, stamps.map { it.signature.hexToBytes() })
        val funding = basis.funding()
        val transaction = RosenTransactionFactory.sourceReport(
            indexer, deal, funding, digest, reportHeight, quorum, "real-source",
            maxOf(currentHeight() + 1, deal.creationHeight),
        )
        val types = mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
        )
        val signed = basis.execute("real-source", transaction, funding, appendFunding = false, types = types, verificationTree = contracts.dealTree)
        val txid = signed.getValue("id").jsonPrimitive.content
        recordSource(waitErgo(txid))
        println(txid)
    }

    private suspend fun destination() {
        journal.optional("real-mergeTransactionId")?.let { txid ->
            recordMerge(txid)
            println(txid)
            return
        }
        val terms = terms()
        val userAddress = journal.required("userErgoAddress")
        val testUsd = journal.required("testUsdTokenId")
        val paymentTxid = journal.transactionId("destinationPaymentTransactionId") {
            val request = buildJsonObject {
                put("requests", JsonArray(listOf(buildJsonObject {
                    put("address", userAddress)
                    put("value", 1_000_000L)
                    put("assets", JsonArray(listOf(buildJsonObject {
                        put("tokenId", testUsd)
                        put("amount", REAL_DEAL_TESTUSD_RAW)
                    })))
                })))
                put("fee", 1_000_000L)
            }
            node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
        }
        val payment = waitErgo(paymentTxid, 1)
        val outputIndex = destinationOutputIndex(payment, userAddress, testUsd)
        journal.update("destinationPaymentOutputIndex", outputIndex)
        val reportHeight = journal.optional("destinationReportHeight")?.toLong() ?: currentHeight().toLong().also {
            journal.update("destinationReportHeight", it)
        }
        val stamps = destinationStamps(terms, paymentTxid, outputIndex, userAddress, testUsd, reportHeight)
        val digest = stamps.first().eventDigest.hexToBytes()
        require(stamps.all { it.eventDigest.contentEquals(digest.toHex(), ignoreCase = true) })
        journal.update("destinationEventDigest", digest.toHex())
        output.resolve("destination-stamps.json").writeText(JsonArray(stamps.map { JsonPrimitive(it.signature) }).toString())

        val deal = basis.deal()
        val tracker = basis.tracker()
        val vault = basis.vault()
        val action = basis.action(manifest.serviceMergeActionNft)
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        indexer.registerActionGenesis(action, manifest.serviceMergeActionNft)
        val quorum = QuorumStamp(ByteArray(5) { it.toByte() }, stamps.map { it.signature.hexToBytes() })
        val funding = basis.funding()
        val transaction = RosenTransactionFactory.serviceMerge(
            indexer, deal, funding, digest, reportHeight, quorum, "real-merge",
            maxOf(currentHeight() + 1, deal.creationHeight),
        )
        val types = mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
            1 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6, 7, 8, 9, 10)),
        )
        val signed = basis.execute("real-merge", transaction, funding, appendFunding = false, types = types)
        val txid = signed.getValue("id").jsonPrimitive.content
        recordMerge(txid)
        println(txid)
    }

    private suspend fun verify() {
        val mergeTxid = journal.required("real-mergeTransactionId")
        recordMerge(mergeTxid)
        val merge = Json.parseToJsonElement(output.resolve("real-merge-signed.json").readText()).jsonObject
        val vault = basis.vault()
        require(vault.value == 16_000_000L)
        require(vault.token(1).amount == REAL_DEAL_VAULT_TESTUSD_RAW - 24)
        require(vault.token(2).amount == 2L)
        require(vault.longs(8)[0] == 0L)
        val dealToken = journal.required("dealTokenId")
        val dealBoxes = node.getJson("/blockchain/box/unspent/byTokenId/$dealToken?limit=100").jsonArray
        require(dealBoxes.size == 1 && dealBoxes.single().jsonObject.getValue("boxId").jsonPrimitive.content == vault.id)
        merge.getValue("outputs").jsonArray.drop(1).take(4).forEach { output ->
            require(output.jsonObject.getValue("value").jsonPrimitive.long == 1_000_000L)
            val assets = output.jsonObject.getValue("assets").jsonArray
            require(assets.size == 1 && assets.single().jsonObject.getValue("tokenId").jsonPrimitive.content == journal.required("testUsdTokenId"))
            require(assets.single().jsonObject.getValue("amount").jsonPrimitive.long == 6L)
        }
        val destination = waitErgo(journal.required("destinationPaymentTransactionId"))
        destinationOutputIndex(destination, journal.required("userErgoAddress"), journal.required("testUsdTokenId"))
        val terms = terms()
        val proof = Json.parseToJsonElement(output.resolve("source-proof.json").readText()).jsonObject
        val sourceResult = wallet.checkTxProof(
            journal.required("sourcePaymentTransactionId"), journal.required("serviceMoneroAddress"),
            ProofMessage.proofMessage(terms.dealId), proof.getValue("signature").jsonPrimitive.content,
        )
        require(sourceResult.good && !sourceResult.inPool && sourceResult.received == REAL_DEAL_XMR_PICONERO.toULong())
        val report = buildJsonObject {
            put("dealId", terms.dealId.toHex())
            put("sourceEventDigest", journal.required("sourceEventDigest"))
            put("sourceReportTransactionId", journal.required("real-sourceTransactionId"))
            put("destinationPaymentTransactionId", journal.required("destinationPaymentTransactionId"))
            put("serviceMergeTransactionId", mergeTxid)
            put("receivedPiconero", REAL_DEAL_XMR_PICONERO)
            put("receivedTestUsdRaw", REAL_DEAL_TESTUSD_RAW)
            put("vaultCollateralRaw", vault.token(1).amount)
            put("vaultNanoErg", vault.value)
            put("vaultOutstanding", vault.longs(8)[0])
            put("dealClosed", true)
            put("allPassed", true)
        }
        output.resolve("real-deal-verification.json").writeText(report.toString())
        println(terms.dealId.toHex())
    }

    private suspend fun sourceStamps(terms: RosenDealTerms, txid: String, proof: String, reportHeight: Long): List<PaymentStamp> {
        val deal = basis.deal()
        val tracker = basis.tracker()
        val secrets = operatorAddresses.take(5).map { basis.secret(it) }
        val now = System.currentTimeMillis() / 1000
        return secrets.mapIndexed { index, secret ->
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
            val signer = paymentSigner(index, secret)
            val pipeline = RosenMoneroPipeline(indexer, InMemoryRosenWatchStore(), daemon, wallet, signer, Network.TESTNET, 5, Slf4jEventLog("RealDealSource"))
            when (val registration = pipeline.register(terms.encode(), journal.required("serviceMoneroAddress"), 0, now + 86_400, null, now)) {
                is RosenMoneroPipeline.RegisterResult.Registered -> Unit
                else -> error("source registration failed: $registration")
            }
            when (val outcome = pipeline.attest(terms.dealId.toHex(), txid, proof, reportHeight, reportHeight, now)) {
                is RosenMoneroPipeline.AttestOutcome.Accepted -> outcome.stamp
                else -> error("source attestation failed for operator $index: $outcome")
            }
        }
    }

    private suspend fun destinationStamps(
        terms: RosenDealTerms,
        txid: String,
        outputIndex: Long,
        userAddress: String,
        testUsd: String,
        reportHeight: Long,
    ): List<PaymentStamp> {
        val deal = basis.deal()
        val tracker = basis.tracker()
        val secrets = operatorAddresses.take(5).map { basis.secret(it) }
        val now = System.currentTimeMillis() / 1000
        return secrets.mapIndexed { index, secret ->
            val indexer = RosenIndexer(manifest)
            indexer.pools[poolNft] = TrackedPool(tracker)
            indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
            val connector = ErgoEvidenceConnector(
                4, "mainnet", indexer, InMemoryEvidenceWatchStore(), paymentSigner(index, secret), 1,
                RosenNodeEvidenceRpc(node), testUsd.hexToBytes(),
            )
            when (val registration = connector.register(EvidenceWatchRequest(terms.encode(), userAddress, 1, now + 86_400, 1, now))) {
                is RegisterResult.Registered -> Unit
                else -> error("destination registration failed: $registration")
            }
            val request = EvidenceRequest(
                terms.dealId.toHex(), terms.encode(), 1, EventLocator(txid, outputIndex), null,
                reportHeight, reportHeight, now,
            )
            when (val outcome = connector.attest(request)) {
                is AttestOutcome.Accepted -> outcome.stamp
                else -> error("destination attestation failed for operator $index: $outcome")
            }
        }
    }

    private fun paymentSigner(index: Int, secret: BigInteger) = RosenPaymentSigner { request ->
        val signature = RosenSchnorr.sign(secret, RosenProtocol.paymentMessage(poolNft.hexToBytes(), request.dealId, request.reportKind, request.eventDigest, request.reportHeight))
        OperatorResult.Accepted(PaymentStamp(
            manifest.deploymentId.toHex(), poolNft, request.dealId.toHex(), request.reportKind,
            request.eventDigest.toHex(), request.reportHeight.toString(), index, signature.toHex(),
        ))
    }

    private suspend fun ensureAddresses() {
        if (journal.optional("userMoneroAddress") == null) journal.update("userMoneroAddress", wallet.createAddress())
        if (journal.optional("serviceMoneroAddress") == null) journal.update("serviceMoneroAddress", wallet.createAddress())
        if (journal.optional("userErgoAddress") == null) {
            val address = node.getJson("/wallet/deriveNextKey").jsonObject.getValue("address").jsonPrimitive.content
            journal.update("userErgoAddress", address)
        }
    }

    private suspend fun terms(): RosenDealTerms {
        journal.optional("termsHex")?.let { return RosenDealTerms.decode(it.hexToBytes(), manifest.disputeMinNanoErg) }
        ensureAddresses()
        val signedAt = journal.optional("signedAt")?.toLong() ?: (System.currentTimeMillis() / 1000).also {
            journal.update("signedAt", it)
        }
        val terms = realExchangeTerms(
            journal.required("vaultNftId"), poolNft, journal.required("testUsdTokenId"),
            journal.required("userMoneroAddress"), journal.required("serviceMoneroAddress"), journal.required("userErgoAddress"),
            basis.fundingHash, signedAt, manifest.disputeMinNanoErg * 2,
        )
        journal.update("termsHex", terms.encode().toHex())
        return terms
    }

    private suspend fun currentHeight(): Int {
        repeat(360) {
            try {
                return node.fullHeight()
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
                delay(5_000)
            } catch (_: java.io.IOException) {
                delay(5_000)
            }
        }
        error("timed out reading Ergo height")
    }

    private suspend fun waitErgo(txid: String, confirmations: Int = 0): JsonObject {
        repeat(360) {
            val transaction = try {
                node.transactionById(txid)
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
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

    private suspend fun waitMonero(txid: String, confirmations: Int) {
        repeat(360) {
            val transaction = daemon.getTransactions(listOf(txid)).firstOrNull()
            val inclusion = transaction?.blockHeight
            if (transaction != null && !transaction.inPool && inclusion != null) {
                val current = daemon.getInfo().height
                if (current - inclusion + 1 >= confirmations) return
            }
            delay(10_000)
        }
        error("timed out waiting for Monero transaction $txid")
    }

    private suspend fun recordVault(transactionId: String) {
        repeat(360) {
            val vault = try {
                node.getJson("/blockchain/box/unspent/byTokenId/${journal.required("vaultNftId")}?limit=100").jsonArray
                    .map { it.jsonObject }.singleOrNull {
                        it["transactionId"]?.jsonPrimitive?.content == transactionId
                    }
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
            if (vault != null) {
                require(vault.getValue("value").jsonPrimitive.long == 20_000_000L)
                val assets = vault.getValue("assets").jsonArray.associate {
                    it.jsonObject.getValue("tokenId").jsonPrimitive.content to it.jsonObject.getValue("amount").jsonPrimitive.long
                }
                require(assets[journal.required("vaultNftId")] == 1L)
                require(assets[journal.required("testUsdTokenId")] == REAL_DEAL_VAULT_TESTUSD_RAW)
                require(assets[journal.required("dealTokenId")] == 2L)
                journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
                return
            }
            delay(5_000)
        }
        error("timed out waiting for vault transaction $transactionId")
    }

    private suspend fun recordCommit(transaction: JsonObject) {
        val vault = basis.outputsByToken(transaction, journal.required("vaultNftId")).single()
        val deal = basis.outputByRegister(transaction, "R4", terms().let { it.dealId.toHex() })
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
        journal.update("dealBoxId", deal.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun recordSource(transaction: JsonObject) {
        val deal = basis.outputByRegister(transaction, "R4", terms().let { it.dealId.toHex() })
        val action = basis.outputsByToken(transaction, manifest.sourceReportActionNft).single()
        journal.update("dealBoxId", deal.getValue("boxId").jsonPrimitive.content)
        journal.update("sourceActionId", action.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun recordMerge(transactionId: String) {
        val vault = confirmedOutputByToken(journal.required("vaultNftId"), transactionId)
        val action = confirmedOutputByToken(manifest.serviceMergeActionNft, transactionId)
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
        journal.update("mergeActionId", action.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun confirmedOutputByToken(tokenId: String, transactionId: String): JsonObject {
        repeat(360) {
            val output = try {
                node.getJson("/blockchain/box/unspent/byTokenId/$tokenId?limit=100").jsonArray
                    .map { it.jsonObject }.singleOrNull {
                        it["transactionId"]?.jsonPrimitive?.content == transactionId
                    }
            } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
                null
            } catch (_: java.io.IOException) {
                null
            }
            if (output != null) return output
            delay(5_000)
        }
        error("timed out waiting for output of $transactionId with token $tokenId")
    }

    private fun destinationOutputIndex(transaction: JsonObject, userAddress: String, testUsd: String): Long {
        val proposition = Address.create(userAddress).ergoAddress.script().bytes().toHex()
        val matches = transaction.getValue("outputs").jsonArray.mapIndexed { index, output ->
            index to output.jsonObject
        }.filter { (_, output) ->
            val token = output["assets"]?.jsonArray.orEmpty().singleOrNull {
                it.jsonObject["tokenId"]?.jsonPrimitive?.content == testUsd
            }?.jsonObject
            output["ergoTree"]?.jsonPrimitive?.content == proposition && token?.get("amount")?.jsonPrimitive?.long == REAL_DEAL_TESTUSD_RAW
        }
        require(matches.size == 1) { "expected one exact testUSD destination output" }
        return matches.single().first.toLong()
    }

    private fun vaultGenesisRequest(testUsd: String, vaultNft: String, dealToken: String): JsonObject = buildJsonObject {
        put("requests", JsonArray(listOf(buildJsonObject {
            put("address", ErgoTreeContract(contracts.vaultTree, NetworkType.MAINNET).toAddress().toString())
            put("value", 20_000_000L)
            put("assets", JsonArray(listOf(
                asset(vaultNft, 1), asset(testUsd, REAL_DEAL_VAULT_TESTUSD_RAW), asset(dealToken, 2),
            )))
            put("registers", buildJsonObject {
                val ownerKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
                put("R4", register(SigmaBridge.geConst(SigmaBridge.groupElement(ownerKey))))
                put("R5", register(SigmaBridge.avlConst(SigmaBridge.avlEmptyInsertOnly().tree())))
                put("R6", register(SigmaBridge.longConst(-1)))
                put("R7", register(SigmaBridge.longConst(0)))
                put("R8", register(SigmaBridge.longCollConst(listOf(0, 0))))
                put("R9", register(SigmaBridge.bytesConst(poolNft.hexToBytes())))
            })
        })))
        put("fee", 1_000_000L)
    }
}

private fun assetJournal(tokenId: String, transactionId: String, amount: Long) = buildJsonObject {
    put("tokenId", tokenId)
    put("transactionId", transactionId)
    put("amount", amount)
}

private fun asset(id: String, amount: Long) = buildJsonObject {
    put("tokenId", id)
    put("amount", amount)
}

private fun register(value: sigma.ast.EvaluatedValue<out sigma.ast.SType>) = JsonPrimitive(SigmaBridge.serializeConstant(value).toHex())

fun main(args: Array<String>) = runBlocking {
    require(args.size == 7) {
        "usage: RosenRealDealDeploy <stage> <node-url> <api-key> <pool-directory> <output-directory> <monero-daemon-url> <monero-wallet-url>"
    }
    val poolDirectory = File(args[3]).absoluteFile
    val output = File(args[4]).absoluteFile
    output.mkdirs()
    listOf("assets.json", "action-assets.json", "test-rsn.json", "operators.json", "top-up-state.json").forEach { name ->
        val target = output.resolve(name)
        if (!target.exists()) poolDirectory.resolve(name).copyTo(target)
    }
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "topUp")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val operators = Json.parseToJsonElement(output.resolve("operators.json").readText()).jsonArray.map {
        it.jsonObject.getValue("address").jsonPrimitive.content
    }
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds)
    val contracts = RosenRuntimeContracts(manifest, "mainnet")
    val node = RosenErgoNode(args[1], args[2])
    val client = HttpClient()
    try {
        RealDealDriver(
            output, node, RosenNodeChainGateway(node),
            HttpMoneroDaemonRpc(args[5], client), HttpMoneroWalletRpc(args[6], client),
            manifest, contracts, fundingAddress, operators,
        ).execute(args[0])
    } finally {
        client.close()
        node.close()
    }
}
