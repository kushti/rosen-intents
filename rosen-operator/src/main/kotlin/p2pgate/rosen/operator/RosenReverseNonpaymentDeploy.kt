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
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.monero.verifier.Keystore
import sigmastate.crypto.DLogProtocol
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

internal const val REVERSE_TESTUSD_RAW = 5_000L
internal const val REVERSE_XMR_PICONERO = 500_000_000_000L
internal const val REVERSE_BACKUP_TESTUSD_RAW = 4_973L
internal const val REVERSE_VAULT_FUNDING_RAW = 10_000L

internal fun reverseNonpaymentTerms(
    vaultNft: String,
    poolNft: String,
    testUsdToken: String,
    userMoneroAddress: String,
    userErgoAddress: String,
    serviceErgoAddress: String,
    backupRecipientHash: String,
    nonce: Long,
    signedAt: Long,
    maxDisputeNanoErg: Long,
): RosenDealTerms {
    val vaultId = vaultNft.hexToBytes()
    val userMonero = p2pgate.monero.MoneroAddress.decodeAddress(userMoneroAddress)
    val userScript = Address.create(userErgoAddress).ergoAddress.script().bytes()
    val serviceScript = Address.create(serviceErgoAddress).ergoAddress.script().bytes()
    return RosenDealTerms(
        vaultId = vaultId,
        nonce = nonce,
        sourceChain = 4,
        sourceAsset = testUsdToken.hexToBytes(),
        sourceAddress = ChainRecipient.commitment("ergo", 4, 0, vaultId, nonce, userScript, REVERSE_TESTUSD_RAW),
        serviceDepositAddress = ChainRecipient.commitment("ergo", 4, 1, vaultId, nonce, serviceScript, REVERSE_TESTUSD_RAW),
        backupRecipientHash = backupRecipientHash.hexToBytes(),
        sourceAmount = REVERSE_TESTUSD_RAW,
        destinationChain = 1,
        destinationAsset = ByteArray(32),
        receivingAddress = RosenMonero.addressCommitment(userMonero, RosenMonero.AddressField.RECEIVING, vaultId, nonce, REVERSE_XMR_PICONERO),
        minimumReceiveAmount = REVERSE_XMR_PICONERO,
        signedAt = signedAt,
        sourcePoolId = poolNft.hexToBytes(),
        destinationPoolId = poolNft.hexToBytes(),
        payoutAmount = REVERSE_TESTUSD_RAW,
        maxDisputeNanoErg = maxDisputeNanoErg,
        minimumPayoutAmount = REVERSE_TESTUSD_RAW,
    )
}

private class ReverseNonpaymentDriver(
    private val output: File,
    private val previousOutput: File,
    private val node: RosenErgoNode,
    private val chain: RosenNodeChainGateway,
    private val wallet: HttpMoneroWalletRpc,
    private val manifest: DeploymentManifest,
    private val contracts: RosenRuntimeContracts,
    private val fundingAddress: String,
    private val operatorAddresses: List<String>,
    private val feeAddress: String,
    private val feeSecret: BigInteger,
) {
    private val journal = RealDealJournal(output.resolve("basis-state.json"))
    private val basis by lazy { BasisDriver(output, node, chain, manifest, contracts, fundingAddress, operatorAddresses) }
    private val poolNft = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
        .getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content

    suspend fun execute(stage: String) {
        when (stage) {
            "setup" -> setup()
            "commit" -> commit()
            "source" -> source()
            "payout" -> payout()
            "verify" -> verify()
            else -> error("unknown reverse non-payment stage $stage")
        }
    }

    private suspend fun setup() {
        journal.optional("termsHex")?.let {
            println(terms().dealId.toHex())
            return
        }
        if (journal.optional("testUsdTokenId") == null) {
            val previousAssets = Json.parseToJsonElement(previousOutput.resolve("vault-assets.json").readText()).jsonObject
            journal.update("testUsdTokenId", previousAssets.getValue("collateral").jsonObject.getValue("tokenId").jsonPrimitive.content)
        }
        val testUsd = journal.required("testUsdTokenId")
        val vaultNft = issueAsset("vaultNftId", "RosenReverseVaultNFT", "Rosen reverse non-payment vault NFT", 1)
        val dealToken = issueAsset("dealTokenId", "RosenReverseDealToken", "Rosen reverse non-payment deal token", 2)
        output.resolve("vault-assets.json").writeText(buildJsonObject {
            put("collateral", buildJsonObject {
                put("tokenId", testUsd)
                put("amount", REVERSE_VAULT_FUNDING_RAW)
            })
            put("vaultNft", buildJsonObject {
                put("tokenId", vaultNft)
                put("amount", 1)
            })
            put("dealToken", buildJsonObject {
                put("tokenId", dealToken)
                put("amount", 2)
            })
        }.toString())
        if (journal.optional("vaultBoxId") == null) {
            val requiredTokens = listOf(
                RosenToken(vaultNft, 1),
                RosenToken(testUsd, REVERSE_VAULT_FUNDING_RAW),
                RosenToken(dealToken, 2),
            )
            val fundingBoxes = mutableListOf<RosenBox>()
            requiredTokens.forEach { required ->
                if (fundingBoxes.none { box -> box.tokens.any { it.id == required.id && it.amount >= required.amount } }) {
                    val box = basis.confirmedFunding(fundingAddress, required.id, required.amount)
                    require(fundingBoxes.none { it.id == box.id }) { "vault funding box selected twice" }
                    fundingBoxes += box
                }
            }
            val funding = fundingBoxes.first()
            val ownerKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
            val deployment = RosenVaultDeployment(
                vaultNft, testUsd, dealToken, REVERSE_VAULT_FUNDING_RAW, 2, 20_000_000L,
                ownerKey.toHex(), basis.fundingHash, poolNft,
            )
            val height = maxOf(currentHeight() + 1, fundingBoxes.maxOf { it.creationHeight })
            val transaction = RosenDeploymentFactory.vaultGenesis(manifest, deployment, fundingBoxes, "vaultGenesis", height)
            val txid = journal.transactionId("vaultGenesisTransactionId") {
                val signed = basis.execute(
                    "vaultGenesis", transaction, funding, appendFunding = false,
                    fundedOutputsNanoErg = 20_000_000L, fundedTokens = requiredTokens, types = emptyMap(),
                    signingSecrets = listOf(basis.secret(fundingAddress)), additionalFunding = fundingBoxes.drop(1),
                )
                output.resolve("vault-genesis.json").writeText(signed.toString())
                signed.getValue("id").jsonPrimitive.content
            }
            recordVault(txid)
        }
        if (journal.optional("sourceActionBoxId") == null) {
            val existing = runCatching { basis.action(manifest.sourceReportActionNft) }.getOrNull()
            if (existing != null) {
                journal.update("sourceActionBoxId", existing.id)
            } else {
                val txid = journal.transactionId("sourceActionGenesisTransactionId") {
                    val request = buildJsonObject {
                        put("requests", JsonArray(listOf(buildJsonObject {
                            put("address", ErgoTreeContract(contracts.sourceReportTree, NetworkType.MAINNET).toAddress().toString())
                            put("value", 1_000_000L)
                            put("assets", JsonArray(listOf(reverseAsset(manifest.sourceReportActionNft, 1))))
                        })))
                        put("fee", 1_000_000L)
                    }
                    node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
                }
                val action = confirmedOutputByToken(manifest.sourceReportActionNft, txid)
                journal.update("sourceActionBoxId", action.getValue("boxId").jsonPrimitive.content)
            }
        }
        ensureAddresses()
        val tracked = basis.vault()
        journal.update("initialVaultNanoErg", tracked.value)
        journal.update("initialVaultCollateralRaw", tracked.token(1).amount)
        val nonce = tracked.long(6) + 1
        require(nonce == 0L) { "expected an empty reverse vault" }
        val signedAt = journal.optional("signedAt")?.toLong() ?: (System.currentTimeMillis() / 1000).also {
            journal.update("signedAt", it)
        }
        val terms = reverseNonpaymentTerms(
            vaultNft, poolNft, testUsd,
            journal.required("userMoneroAddress"), journal.required("userErgoAddress"), journal.required("serviceErgoAddress"),
            basis.fundingHash, nonce, signedAt, manifest.disputeMinNanoErg * 2,
        )
        journal.update("termsHex", terms.encode().toHex())
        println(terms.dealId.toHex())
    }

    private suspend fun commit() {
        journal.optional("reverse-commitTransactionId")?.let { txid ->
            recordCommit(waitErgo(txid))
            println(txid)
            return
        }
        val terms = terms()
        val vault = basis.vault()
        val tracker = basis.tracker()
        require(terms.nonce == vault.long(6) + 1)
        val ownerPublicKey = Address.create(fundingAddress).getPublicKeyGE().getEncoded().toArray() as ByteArray
        require(vault.group(4).contentEquals(ownerPublicKey))
        operatorAddresses.take(5).forEachIndexed { index, address ->
            val publicKey = Address.create(address).getPublicKeyGE().getEncoded().toArray() as ByteArray
            require(tracker.byteLists(4)[index].contentEquals(publicKey))
        }
        val helper = SigmaBridge.avlEmptyInsertOnly()
        val expectedEmptyTree = SigmaBridge.avlDigest(helper.tree())
        require(vault.tree(5).contentEquals(expectedEmptyTree)) {
            "vault AVL root differs from empty tree: ${vault.tree(5).toHex()} != ${expectedEmptyTree.toHex()}"
        }
        helper.insert(ByteBuffer.allocate(8).putLong(terms.nonce + 1).array(), terms.dealId)
        val proof = helper.proof()
        val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
        val verifier = SigmaBridge.avlVerifier(vault.tree(5), proof, 8, -1)
        require(SigmaBridge.avlInsert(verifier, ByteBuffer.allocate(8).putLong(terms.nonce + 1).array(), terms.dealId)) {
            "AVL insertion proof rejected for deal ${terms.dealId.toHex()} and root ${vault.tree(5).toHex()}"
        }
        require(SigmaBridge.avlVerifierDigest(verifier).contentEquals(updatedTree))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        val serviceSignature = RosenSchnorr.sign(basis.secret(fundingAddress), RosenProtocol.serviceMessage(terms.encode()))
        require(RosenSchnorr.verify(ownerPublicKey, RosenProtocol.serviceMessage(terms.encode()), serviceSignature))
        val quorum = basis.quorum(RosenProtocol.preDealMessage(poolNft.hexToBytes(), terms.dealId))
        val transaction = RosenTransactionFactory.commit(
            indexer, terms, serviceSignature, quorum, updatedTree, proof, "reverse-commit",
            maxOf(currentHeight() + 1, vault.creationHeight),
        )
        val funding = funding()
        val signed = basis.execute(
            "reverse-commit", transaction, funding, appendFunding = true,
            types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0, 7))), feeAddress = feeAddress, signingSecrets = listOf(feeSecret), verificationTree = contracts.vaultTree,
        )
        val txid = signed.getValue("id").jsonPrimitive.content
        recordCommit(waitErgo(txid))
        println(txid)
    }

    private suspend fun source() {
        journal.optional("reverse-sourceTransactionId")?.let { txid ->
            recordSource(waitErgo(txid))
            println(txid)
            return
        }
        val terms = terms()
        val serviceAddress = journal.required("serviceErgoAddress")
        val testUsd = journal.required("testUsdTokenId")
        val paymentTxid = journal.transactionId("sourcePaymentTransactionId") {
            val funding = basis.confirmedFunding(fundingAddress, testUsd, REVERSE_TESTUSD_RAW)
            val serviceTree = Address.create(serviceAddress).ergoAddress.script()
            val serviceHash = SigmaBridge.blake2b256(serviceTree.bytes()).toHex()
            val height = currentHeight() + 1
            val output = RosenBox(
                "sourcePayment:0", serviceHash, 1_000_000L, height,
                listOf(RosenToken(testUsd, REVERSE_TESTUSD_RAW)), emptyMap(),
            )
            val transaction = ChainTransaction("sourcePayment", height, emptyList(), emptyList(), listOf(output), emptyMap())
            basis.execute(
                "sourcePayment", transaction, funding, appendFunding = true, fundedOutputsNanoErg = 1_000_000L,
                fundedTokens = listOf(RosenToken(testUsd, REVERSE_TESTUSD_RAW)), types = emptyMap(),
                feeAddress = serviceAddress, signingSecrets = listOf(basis.secret(fundingAddress)),
            ).getValue("id").jsonPrimitive.content
        }
        val payment = waitErgo(paymentTxid, 1)
        val outputIndex = paymentOutputIndex(payment, serviceAddress, testUsd, REVERSE_TESTUSD_RAW)
        journal.update("sourcePaymentOutputIndex", outputIndex)
        val reportHeight = journal.optional("sourceReportHeight")?.toLong() ?: currentHeight().toLong().also {
            journal.update("sourceReportHeight", it)
        }
        val stamps = sourceStamps(terms, paymentTxid, outputIndex, serviceAddress, testUsd, reportHeight)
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
        val funding = funding()
        val transaction = RosenTransactionFactory.sourceReport(
            indexer, deal, funding, digest, reportHeight, quorum, "reverse-source",
            maxOf(currentHeight() + 1, deal.creationHeight),
        )
        val types = mapOf(
            0 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
            2 to RosenContextTypes(longVariables = setOf(3), byteVariables = setOf(0, 1, 6)),
        )
        val signed = basis.execute("reverse-source", transaction, funding, appendFunding = false, feeAddress = feeAddress, signingSecrets = listOf(feeSecret), types = types, verificationTree = contracts.dealTree)
        val txid = signed.getValue("id").jsonPrimitive.content
        recordSource(waitErgo(txid))
        journal.update("sourceDeadline", reportHeight + RosenContractTiming.SERVICE_TIMEOUT)
        println(txid)
    }

    private suspend fun payout() {
        journal.optional("reverse-payoutTransactionId")?.let { txid ->
            recordPayout(waitErgo(txid))
            println(txid)
            return
        }
        val terms = terms()
        val deadline = journal.optional("sourceDeadline")?.toLong() ?: basis.deal().longs(7)[4]
        journal.update("sourceDeadline", deadline)
        println("waiting for Ergo height greater than $deadline")
        while (currentHeight() <= deadline) delay(30_000)

        val deal = basis.deal()
        val vault = basis.vault()
        val tracker = basis.tracker()
        val action = basis.action(manifest.userPayoutActionNft)
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolNft] = TrackedPool(tracker)
        indexer.deals[deal.bytes(4).toHex()] = TrackedDeal(deal)
        indexer.vaults[vault.token(0).id] = TrackedVault(vault)
        indexer.registerActionGenesis(action, manifest.userPayoutActionNft)
        val funding = funding()
        val transaction = RosenTransactionFactory.userPayout(
            indexer, deal, funding, "reverse-payout",
            maxOf(currentHeight() + 1, maxOf(deal.creationHeight, vault.creationHeight)),
        )
        val types = mapOf(
            0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            1 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
            2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 3, 4, 5, 6)),
        )
        val signed = basis.execute("reverse-payout", transaction, funding, appendFunding = false, feeAddress = feeAddress, signingSecrets = listOf(feeSecret), types = types)
        val txid = signed.getValue("id").jsonPrimitive.content
        recordPayout(waitErgo(txid))
        println(txid)
    }

    private suspend fun verify() {
        val payoutTxid = journal.required("reverse-payoutTransactionId")
        val payout = waitErgo(payoutTxid)
        val vault = basis.vault()
        require(vault.value == journal.required("initialVaultNanoErg").toLong() - 5_000_000L)
        require(vault.token(1).amount == journal.required("initialVaultCollateralRaw").toLong() - REVERSE_TESTUSD_RAW)
        require(vault.token(2).amount == 2L)
        require(vault.longs(8)[0] == 0L)
        require(vault.long(6) == 0L)
        val amounts = listOf(10L, 10L, 2L, 5L, REVERSE_BACKUP_TESTUSD_RAW)
        payout.getValue("outputs").jsonArray.drop(1).take(5).forEachIndexed { index, output ->
            require(output.jsonObject.getValue("value").jsonPrimitive.long == 1_000_000L)
            val assets = output.jsonObject.getValue("assets").jsonArray
            require(assets.size == 1)
            require(assets.single().jsonObject.getValue("tokenId").jsonPrimitive.content == journal.required("testUsdTokenId"))
            require(assets.single().jsonObject.getValue("amount").jsonPrimitive.long == amounts[index])
        }
        val backup = payout.getValue("outputs").jsonArray[5].jsonObject
        val backupScript = Address.create(fundingAddress).ergoAddress.script().bytes().toHex()
        require(backup.getValue("ergoTree").jsonPrimitive.content == backupScript)
        val dealBoxes = node.getJson("/blockchain/box/unspent/byTokenId/${journal.required("dealTokenId")}?limit=100").jsonArray
        require(dealBoxes.size == 1 && dealBoxes.single().jsonObject.getValue("boxId").jsonPrimitive.content == vault.id)
        val sourcePayment = waitErgo(journal.required("sourcePaymentTransactionId"))
        paymentOutputIndex(sourcePayment, journal.required("serviceErgoAddress"), journal.required("testUsdTokenId"), REVERSE_TESTUSD_RAW)
        require(journal.optional("destinationPaymentTransactionId") == null)
        val report = buildJsonObject {
            put("dealId", terms().dealId.toHex())
            put("sourcePaymentTransactionId", journal.required("sourcePaymentTransactionId"))
            put("sourceReportTransactionId", journal.required("reverse-sourceTransactionId"))
            put("sourceEventDigest", journal.required("sourceEventDigest"))
            put("sourceDeadline", journal.required("sourceDeadline"))
            put("userPayoutTransactionId", payoutTxid)
            put("sourcePaidTestUsdRaw", REVERSE_TESTUSD_RAW)
            put("destinationPaidPiconero", 0)
            put("backupReceivedTestUsdRaw", REVERSE_BACKUP_TESTUSD_RAW)
            put("protocolFeesTestUsdRaw", REVERSE_TESTUSD_RAW - REVERSE_BACKUP_TESTUSD_RAW)
            put("vaultCollateralRaw", vault.token(1).amount)
            put("vaultNanoErg", vault.value)
            put("vaultOutstanding", vault.longs(8)[0])
            put("dealClosed", true)
            put("allPassed", true)
        }
        output.resolve("reverse-nonpayment-verification.json").writeText(report.toString())
        println(terms().dealId.toHex())
    }

    private suspend fun sourceStamps(
        terms: RosenDealTerms,
        txid: String,
        outputIndex: Long,
        serviceAddress: String,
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
            when (val registration = connector.register(EvidenceWatchRequest(terms.encode(), serviceAddress, 0, now + 86_400, 1, now))) {
                is RegisterResult.Registered -> Unit
                else -> error("source registration failed: $registration")
            }
            val request = EvidenceRequest(
                terms.dealId.toHex(), terms.encode(), 0, EventLocator(txid, outputIndex), null,
                reportHeight, reportHeight, now,
            )
            when (val outcome = connector.attest(request)) {
                is AttestOutcome.Accepted -> outcome.stamp
                else -> error("source attestation failed for operator $index: $outcome")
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

    private suspend fun funding(): RosenBox {
        try {
            return basis.funding(feeAddress)
        } catch (error: IllegalStateException) {
            if (error.message != "no free basis funding box") throw error
        }
        journal.optional("reverse-fee-fundingTransactionId")?.let { txid ->
            waitErgo(txid, 1)
            return basis.funding(feeAddress)
        }
        val source = basis.funding()
        val feeTree = Address.create(feeAddress).ergoAddress.script()
        val feeHash = SigmaBridge.blake2b256(feeTree.bytes()).toHex()
        val height = currentHeight() + 1
        val output = RosenBox("reverse-fee-funding:0", feeHash, 10_000_000L, height, emptyList(), emptyMap())
        val transaction = ChainTransaction("reverse-fee-funding", height, emptyList(), emptyList(), listOf(output), emptyMap())
        val signed = basis.execute(
            "reverse-fee-funding", transaction, source, appendFunding = true, fundedOutputsNanoErg = 10_000_000L, types = emptyMap(),
            feeAddress = feeAddress, signingSecrets = listOf(basis.secret(fundingAddress)),
        )
        waitErgo(signed.getValue("id").jsonPrimitive.content, 1)
        return basis.funding(feeAddress)
    }

    private suspend fun ensureAddresses() {
        if (journal.optional("userMoneroAddress") == null) journal.update("userMoneroAddress", wallet.createAddress())
        if (journal.optional("userErgoAddress") == null) {
            journal.update("userErgoAddress", node.getJson("/wallet/deriveNextKey").jsonObject.getValue("address").jsonPrimitive.content)
        }
        if (journal.optional("serviceErgoAddress") == null) {
            journal.update("serviceErgoAddress", node.getJson("/wallet/deriveNextKey").jsonObject.getValue("address").jsonPrimitive.content)
        }
    }

    private fun terms(): RosenDealTerms = RosenDealTerms.decode(journal.required("termsHex").hexToBytes(), manifest.disputeMinNanoErg, manifest.minimumPayoutAmount)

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
        repeat(720) {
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
            node.postJson("/wallet/transaction/send", request).jsonPrimitive.content
        }
        val transaction = waitErgo(txid)
        val tokenId = transaction.getValue("inputs").jsonArray.first().jsonObject.getValue("boxId").jsonPrimitive.content
        journal.update(tokenKey, tokenId)
        return tokenId
    }

    private suspend fun recordVault(transactionId: String) {
        val vault = confirmedOutputByToken(journal.required("vaultNftId"), transactionId)
        require(vault.getValue("value").jsonPrimitive.long == 20_000_000L)
        val assets = vault.getValue("assets").jsonArray.associate {
            it.jsonObject.getValue("tokenId").jsonPrimitive.content to it.jsonObject.getValue("amount").jsonPrimitive.long
        }
        require(assets[journal.required("vaultNftId")] == 1L)
        require(assets[journal.required("testUsdTokenId")] == REVERSE_VAULT_FUNDING_RAW)
        require(assets[journal.required("dealTokenId")] == 2L)
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun confirmedOutputByToken(tokenId: String, transactionId: String): JsonObject {
        repeat(360) {
            val output = try {
                node.getJson("/blockchain/box/unspent/byTokenId/$tokenId?limit=100").jsonArray
                    .map { it.jsonObject }.singleOrNull { it["transactionId"]?.jsonPrimitive?.content == transactionId }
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

    private suspend fun recordCommit(transaction: JsonObject) {
        val vault = basis.outputsByToken(transaction, journal.required("vaultNftId")).single()
        val deal = basis.outputByRegister(transaction, "R4", terms().dealId.toHex())
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
        journal.update("dealBoxId", deal.getValue("boxId").jsonPrimitive.content)
    }

    private suspend fun recordSource(transaction: JsonObject) {
        val deal = basis.outputByRegister(transaction, "R4", terms().dealId.toHex())
        val action = basis.outputsByToken(transaction, manifest.sourceReportActionNft).single()
        journal.update("dealBoxId", deal.getValue("boxId").jsonPrimitive.content)
        journal.update("sourceActionId", action.getValue("boxId").jsonPrimitive.content)
    }

    private fun recordPayout(transaction: JsonObject) {
        val vault = basis.outputsByToken(transaction, journal.required("vaultNftId")).single()
        journal.update("vaultBoxId", vault.getValue("boxId").jsonPrimitive.content)
    }

    private fun paymentOutputIndex(transaction: JsonObject, recipient: String, testUsd: String, amount: Long): Long {
        val proposition = Address.create(recipient).ergoAddress.script().bytes().toHex()
        val matches = transaction.getValue("outputs").jsonArray.mapIndexed { index, output ->
            index to output.jsonObject
        }.filter { (_, output) ->
            val token = output["assets"]?.jsonArray.orEmpty().singleOrNull {
                it.jsonObject["tokenId"]?.jsonPrimitive?.content == testUsd
            }?.jsonObject
            output["ergoTree"]?.jsonPrimitive?.content == proposition && token?.get("amount")?.jsonPrimitive?.long == amount
        }
        require(matches.size == 1) { "expected one exact testUSD output" }
        return matches.single().first.toLong()
    }
}

private fun reverseAsset(id: String, amount: Long) = buildJsonObject {
    put("tokenId", id)
    put("amount", amount)
}

private fun loadReverseFeeSecret(keyFile: File, passFile: File): BigInteger {
    val passphrase = if (passFile.exists()) {
        passFile.readText().trim().toCharArray()
    } else {
        val generated = ByteArray(24).also(java.security.SecureRandom()::nextBytes).toHex()
        passFile.parentFile.mkdirs()
        java.nio.file.Files.createFile(passFile.toPath())
        runCatching {
            java.nio.file.Files.setPosixFilePermissions(passFile.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        }
        passFile.writeText(generated)
        generated.toCharArray()
    }
    if (!keyFile.exists()) {
        Keystore.write(keyFile, passphrase, ByteArray(32).also(java.security.SecureRandom()::nextBytes))
    }
    return BigInteger(1, Keystore.readSecret(keyFile, passphrase))
}

private suspend fun waitReverseTransaction(node: RosenErgoNode, txid: String): JsonObject {
    repeat(360) {
        val transaction = try {
            node.transactionById(txid)
        } catch (_: io.ktor.client.plugins.HttpRequestTimeoutException) {
            null
        } catch (_: java.io.IOException) {
            null
        }
        if (transaction != null) return transaction
        kotlinx.coroutines.delay(5_000)
    }
    error("timed out waiting for transaction $txid")
}

private suspend fun issueReverseSourceAction(output: File, node: RosenErgoNode, fundingAddress: String): String {
    val journal = RealDealJournal(output.resolve("basis-state.json"))
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val tokenId = actionAssets.getValue("sourceReport").jsonObject.getValue("tokenId").jsonPrimitive.content
    val recorded = journal.optional("sourceReportActionNft")
    if (recorded == tokenId) return tokenId
    check(journal.optional("termsHex") == null) { "source report action differs from the action bound to the deal terms" }
    journal.update("sourceReportActionNft", tokenId)
    return tokenId
}

fun main(args: Array<String>) = runBlocking {
    require(args.size == 8) {
        "usage: RosenReverseNonpaymentDeploy <stage> <node-url> <api-key> <previous-deal-directory> <output-directory> <monero-wallet-url> <fee-keystore> <fee-pass-file>"
    }
    val previousOutput = File(args[3]).absoluteFile
    val output = File(args[4]).absoluteFile
    output.mkdirs()
    listOf("assets.json", "action-assets.json", "test-rsn.json", "operators.json").forEach { name ->
        val target = output.resolve(name)
        if (!target.exists()) previousOutput.resolve(name).copyTo(target)
    }
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val operators = Json.parseToJsonElement(output.resolve("operators.json").readText()).jsonArray.map {
        it.jsonObject.getValue("address").jsonPrimitive.content
    }
    val node = RosenErgoNode(args[1], args[2])
    val sourceReportActionNft = issueReverseSourceAction(output, node, fundingAddress)
    val baseManifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds)
        .copy(sourceReportActionNft = sourceReportActionNft)
    val preliminary = RosenRuntimeContracts(
        baseManifest, "mainnet", REVERSE_TESTUSD_RAW,
        checkVaultScriptHash = false, checkSourceReportScriptHash = false,
    )
    val manifest = baseManifest.copy(
        vaultScriptHash = SigmaBridge.blake2b256(preliminary.vaultTree.bytes()).toHex(),
        minimumPayoutAmount = REVERSE_TESTUSD_RAW,
    )
    val contracts = RosenRuntimeContracts(manifest, "mainnet", REVERSE_TESTUSD_RAW)
    val feeSecret = loadReverseFeeSecret(File(args[6]), File(args[7]))
    val feeAddress = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(feeSecret).publicImage(), NetworkType.MAINNET).toString()
    val client = HttpClient()
    try {
        ReverseNonpaymentDriver(
            output, previousOutput, node, RosenNodeChainGateway(node), HttpMoneroWalletRpc(args[5], client),
            manifest, contracts, fundingAddress, operators, feeAddress, feeSecret,
        ).execute(args[0])
    } finally {
        client.close()
        node.close()
    }
}
