package p2pgate.rosen.operator

import java.io.File
import java.math.BigInteger
import io.ktor.client.HttpClient
import org.ergoplatform.appkit.Address
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.Network
import p2pgate.monero.ProofMessage
import p2pgate.monero.verifier.*
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

private const val OTHER_TESTNET_TXID = "6e4cd10cdf416a00e41e8dfa234b45f9eb7e1464897f29c682e9a4ac6ec87066"
private const val OTHER_TESTNET_ADDRESS = "9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"

internal fun substituteMoneroProofCharacter(proof: String): String {
    require(proof.isNotEmpty())
    val replacement = if (proof.last() == '1') '2' else '1'
    return proof.dropLast(1) + replacement
}

internal fun truncateMoneroProof(proof: String): String {
    require(proof.isNotEmpty())
    return proof.dropLast(1)
}

private data class NegativeCase(
    val name: String,
    val expected: String,
    val actual: String,
    val passed: Boolean,
    val good: Boolean? = null,
    val receivedPiconero: ULong? = null,
) {
    fun json(): JsonObject = buildJsonObject {
        put("name", name)
        put("expected", expected)
        put("actual", actual)
        put("passed", passed)
        good?.let { put("good", it) }
        receivedPiconero?.let { put("receivedPiconero", it.toString()) }
    }
}

private class RealMoneroNegativeRunner(
    private val output: File,
    private val daemon: HttpMoneroDaemonRpc,
    private val wallet: HttpMoneroWalletRpc,
    private val txid: String,
    private val address: String,
    private val amount: Long,
    private val inclusionHeight: Long,
    private val signature: String,
    private val poolNft: String,
    private val vaultNft: String,
    private val manifest: DeploymentManifest,
    private val backupHash: String,
) {
    private val addressInfo = p2pgate.monero.MoneroAddress.decodeAddress(address)
    private val cases = mutableListOf<NegativeCase>()

    suspend fun walletCase(
        name: String,
        transactionId: String = txid,
        recipient: String = address,
        message: String = ProofMessage.proofMessage(pipelineTerms(amount).dealId),
        proof: String = signature,
        validBaseline: Boolean = false,
    ) {
        val result = runCatching { wallet.checkTxProof(transactionId, recipient, message, proof) }
        val verdict = result.getOrNull()
        val actual = result.exceptionOrNull()?.let { "rpc_error: ${it.message}" }
            ?: "good=${verdict!!.good},inPool=${verdict.inPool},received=${verdict.received}"
        val passed = if (validBaseline) {
            verdict?.good == true && !verdict.inPool && verdict.received == amount.toULong()
        } else {
            result.isFailure || verdict?.good == false
        }
        cases += NegativeCase(
            name,
            if (validBaseline) "good proof with exact amount" else "good=false or RPC validation error",
            actual,
            passed,
            verdict?.good,
            verdict?.received,
        )
    }

    suspend fun pipelineCase(name: String, expectedAmount: Long, expectedOutcome: String, proof: String = signature) {
        var signingRequests = 0
        val terms = pipelineTerms(expectedAmount)
        val pipeline = pipeline(terms) {
            signingRequests += 1
            val stampSignature = RosenSchnorr.sign(BigInteger.ONE, RosenProtocol.paymentMessage(poolNft.hexToBytes(), it.dealId, it.reportKind, it.eventDigest, it.reportHeight))
            OperatorResult.Accepted(PaymentStamp(manifest.deploymentId.toHex(), poolNft, it.dealId.toHex(), it.reportKind, it.eventDigest.toHex(), it.reportHeight.toString(), 0, stampSignature.toHex()))
        }
        val now = System.currentTimeMillis() / 1000
        val registration = pipeline.register(terms.encode(), address, 0, now + 86_400, null, now)
        require(registration is RosenMoneroPipeline.RegisterResult.Registered) { "$name registration failed: $registration" }
        val outcome = pipeline.attest(terms.dealId.toHex(), txid, proof, inclusionHeight, inclusionHeight, now)
        val actual = when (outcome) {
            is RosenMoneroPipeline.AttestOutcome.Accepted -> "accepted"
            is RosenMoneroPipeline.AttestOutcome.Pending -> "pending:${outcome.confirmations}/${outcome.required}"
            is RosenMoneroPipeline.AttestOutcome.Short -> "wrong_amount"
            is RosenMoneroPipeline.AttestOutcome.Rejected -> outcome.reason
        }
        val passed = actual == expectedOutcome && signingRequests == if (expectedOutcome == "accepted") 1 else 0
        cases += NegativeCase(name, "$expectedOutcome with ${if (expectedOutcome == "accepted") 1 else 0} signing requests", "$actual with $signingRequests signing requests", passed)
    }

    suspend fun underpaymentCase() {
        val terms = pipelineTerms(amount + 1)
        val reboundProof = wallet.getTxProof(txid, address, ProofMessage.proofMessage(terms.dealId))
        pipelineCase("underpayment", amount + 1, "wrong_amount", reboundProof)
    }

    fun report(): JsonObject {
        val allPassed = cases.all { it.passed }
        return buildJsonObject {
            put("network", "testnet")
            put("transactionId", txid)
            put("allPassed", allPassed)
            put("cases", JsonArray(cases.map { it.json() }))
        }
    }

    private fun pipelineTerms(termAmount: Long): RosenDealTerms {
        val depositCommitment = RosenMonero.addressCommitment(addressInfo, RosenMonero.AddressField.SERVICE_DEPOSIT, vaultNft.hexToBytes(), 0, termAmount)
        val receivingCommitment = RosenMonero.addressCommitment(addressInfo, RosenMonero.AddressField.RECEIVING, vaultNft.hexToBytes(), 0, termAmount)
        return RosenDealTerms(
            vaultNft.hexToBytes(), 0, 1, ByteArray(32) { 1 }, depositCommitment, depositCommitment, backupHash.hexToBytes(),
            termAmount, 1, ByteArray(32) { 2 }, receivingCommitment, termAmount, 100, poolNft.hexToBytes(), poolNft.hexToBytes(), 10_000, manifest.disputeMinNanoErg * 2,
        )
    }

    private fun pipeline(terms: RosenDealTerms, signer: RosenPaymentSigner): RosenMoneroPipeline {
        val indexer = RosenIndexer(manifest)
        val deal = RosenBox(
            "real-monero-negative-deal", manifest.dealScriptHash, 8_000_000, inclusionHeight.toInt(),
            listOf(RosenToken("00".repeat(32), 1), RosenToken("01".repeat(32), 10_000)),
            mapOf(
                4 to BytesValue(terms.dealId), 5 to BytesValue(backupHash.hexToBytes()),
                6 to BytesListValue(listOf(vaultNft.hexToBytes(), poolNft.hexToBytes(), poolNft.hexToBytes(), poolNft.hexToBytes(), manifest.uiRecipientHash)),
                7 to LongsValue(listOf(0, 10_000, inclusionHeight, 0, 0, manifest.disputeMinNanoErg * 2, 0)), 8 to BytesValue(ByteArray(0)),
            ),
        )
        indexer.deals[terms.dealId.toHex()] = TrackedDeal(deal)
        return RosenMoneroPipeline(indexer, InMemoryRosenWatchStore(), daemon, wallet, signer, Network.TESTNET, 5, Slf4jEventLog("RealMoneroNegativeCheck"))
    }
}

fun main(args: Array<String>) = runBlocking {
    require(args.size == 4) { "usage: RosenRealMoneroNegativeCheck <daemon-url> <wallet-url> <proof-json> <output-directory>" }
    val output = File(args[3]).absoluteFile
    val proof = Json.parseToJsonElement(File(args[2]).readText()).jsonObject
    val txid = proof.getValue("txid").jsonPrimitive.content
    val address = proof.getValue("address").jsonPrimitive.content
    val amount = proof.getValue("amountPiconero").jsonPrimitive.long
    val inclusionHeight = proof.getValue("inclusionHeight").jsonPrimitive.long
    val signature = proof.getValue("signature").jsonPrimitive.content
    val assets = Json.parseToJsonElement(output.resolve("assets.json").readText()).jsonObject
    val poolNft = assets.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content
    val disputeToken = assets.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val operatorToken = assets.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content
    val vaultNft = Json.parseToJsonElement(output.resolve("vault-assets.json").readText()).jsonObject.getValue("vaultNft").jsonObject.getValue("tokenId").jsonPrimitive.content
    val testRsn = Json.parseToJsonElement(output.resolve("test-rsn.json").readText()).jsonObject.getValue("tokenId").jsonPrimitive.content
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val backupHash = SigmaBridge.blake2b256(Address.create(fundingAddress).ergoAddress.script().bytes()).toHex()
    val client = HttpClient()
    try {
        val runner = RealMoneroNegativeRunner(
            output, HttpMoneroDaemonRpc(args[0], client), HttpMoneroWalletRpc(args[1], client),
            txid, address, amount, inclusionHeight, signature, poolNft, vaultNft,
            liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds), backupHash,
        )
        runner.walletCase("baseline valid proof", validBaseline = true)
        runner.pipelineCase("baseline Rosen attestation", amount, "accepted")
        runner.walletCase("substituted proof character", proof = substituteMoneroProofCharacter(signature))
        runner.walletCase("truncated proof", proof = truncateMoneroProof(signature))
        runner.walletCase("wrong deal message", message = ProofMessage.proofMessage(ByteArray(32) { 9 }))
        runner.walletCase("wrong real transaction", transactionId = OTHER_TESTNET_TXID)
        runner.walletCase("wrong recipient", recipient = OTHER_TESTNET_ADDRESS)
        runner.underpaymentCase()
        runner.walletCase("final untouched proof", validBaseline = true)
        val report = runner.report()
        output.resolve("real-monero-negative-check.json").writeText(report.toString())
        println("allPassed=${report.getValue("allPassed").jsonPrimitive.boolean} cases=${report.getValue("cases").jsonArray.size}")
        require(report.getValue("allPassed").jsonPrimitive.boolean) { "one or more Monero negative checks failed" }
    } finally {
        client.close()
    }
}
