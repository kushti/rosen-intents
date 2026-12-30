package p2pgate.rosen.service.live

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import java.io.File
import java.math.BigInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import org.ergoplatform.appkit.Address
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.monero.ProofMessage
import p2pgate.monero.verifier.HttpMoneroDaemonRpc
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.rosen.connector.ethereum.EthereumHttpRpc
import p2pgate.rosen.evidence.JsonRpcHttpClient
import p2pgate.rosen.offchain.*
import p2pgate.rosen.operator.BasisDriver
import p2pgate.rosen.service.*
import sigmastate.crypto.DLogProtocol

private val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
private val operatorAddresses = listOf(
    "9fS6fFKFR4zFytFM1CmjQTrxf1WfJDeTshH6jH1FiucyxNxE6Ji",
    "9fCPvBoLvQsEyBaEDDButzQ8HPrLMny7rHWZjQinRjDdQV5Fydx",
    "9fQE9LmuvkesPcacQCgnsFjGwcoSD8BAvcj7avVsiFeLNPmcWcE",
    "9h2nQwfUnwmWcLAz5Kxjh9bfixZd5kKqVjqfi8CmQummUVxmxJi",
    "9h8Nn1JPmJrvNaoB2cTxa4JAWtgLF6iBYv5LswCsxuL8mZ4R6W",
    "9eYHZpF8y35BiuABXkK55drDoZSRcKTBaxkdjmHoqUaiRnZ7eGN",
    "9gJBsivpGx9EGW1QEQ1zvp7aqEtrcdj4A7zJL3mTq5zeccD36cW",
    "9ecah6d5XohJU9hHa983i52kiH4Xbd5NSAn7wh7MtZF6TCDDqhL",
)
private val root = File("build/rosen-sepolia-xmr-service-v1")
private val apiJournal = root.resolve("api-journal.jsonl")
private val http = HttpClient(CIO) { install(ContentNegotiation) { json(Json { encodeDefaults = true }) } }

fun main(args: Array<String>) = runBlocking {
    val stage = args.getOrNull(0) ?: "full"
    val node = RosenErgoNode("http://159.89.116.15:11088", System.getenv("ERGO_NODE_API_KEY"))
    val deployment = LiveDeployment(root, node, RosenNodeChainGateway(node), fundingAddress, operatorAddresses)
    try {
        when (stage) {
            "preflight" -> println(node.info())
            "assets" -> deployment.issueAssets()
            "deploy" -> deployment.deploy()
            "paid" -> withRuntime(deployment) { paidDeal(it) }
            "user-default" -> withRuntime(deployment) { userDefaultDeal(it) }
            "service-default" -> withRuntime(deployment) { serviceDefaultDeal(it) }
            "dissolve" -> dissolve(deployment)
            "verify" -> verify(deployment)
            "full" -> {
                deployment.deploy()
                withRuntime(deployment) { runtime ->
                    paidDeal(runtime)
                    userDefaultDeal(runtime)
                    serviceDefaultDeal(runtime)
                }
                dissolve(deployment)
                verify(deployment)
            }
            else -> error("unknown stage $stage")
        }
    } finally {
        node.close()
        http.close()
    }
}

private suspend fun paidDeal(runtime: LiveRuntime) {
    val quote = requestQuote(runtime, "paid")
    val accepted = acceptQuote(runtime, quote)
    val certificate = waitCertificate(runtime, accepted.dealId)
    paySource(runtime, certificate)
    waitDealState(runtime, accepted.dealId, "USER_PAID")
    payDestination(runtime, certificate)
    waitDealState(runtime, accepted.dealId, "SETTLED")
}

private suspend fun userDefaultDeal(runtime: LiveRuntime) {
    val quote = requestQuote(runtime, "user-default")
    val accepted = acceptQuote(runtime, quote)
    val certificate = waitCertificate(runtime, accepted.dealId)
    val commitHeight = runtime.application.dealStatus(accepted.dealId).commitHeight!!
    waitHeight(runtime, commitHeight + 5)
    requestAction(runtime, accepted.dealId, "NO_DEAL_MERGE")
    waitDealState(runtime, accepted.dealId, "REFUNDED")
    journal("user-default-complete", certificate.dealId)
}

private suspend fun serviceDefaultDeal(runtime: LiveRuntime) {
    val quote = requestQuote(runtime, "service-default")
    val accepted = acceptQuote(runtime, quote)
    val certificate = waitCertificate(runtime, accepted.dealId)
    paySource(runtime, certificate)
    val deadline = waitDealState(runtime, accepted.dealId, "USER_PAID").serviceDeadline!!
    waitHeight(runtime, deadline)
    requestAction(runtime, accepted.dealId, "USER_PAYOUT")
    waitDealState(runtime, accepted.dealId, "PAID_OUT")
    journal("service-default-complete", certificate.dealId)
}

private suspend fun requestQuote(runtime: LiveRuntime, label: String): QuoteOption {
    val receiving = runtime.sepoliaWallet.address
    val sourceAddress = runtime.moneroWallet.createAddress()
    val backupTree = Address.create(fundingAddress).ergoAddress.script().bytes()
    val request = QuoteRequestBody(
        sourceChain = 1,
        sourceAsset = "01".repeat(32),
        sourceAddress = sourceAddress,
        sourceAmount = "250000000000",
        destinationChain = 6,
        destinationAsset = LiveRuntime.USDT_ASSET_ID,
        receivingAddress = receiving,
        backupRecipientHash = SigmaBridge.blake2b256(backupTree).toHex(),
        backupRecipientTree = backupTree.toHex(),
    )
    val response = postEnvelope(runtime, "/v1/service/quotes", MessageTypes.QUOTE_REQUEST, request, label)
    val options = Json.decodeFromJsonElement(QuoteResponseBody.serializer(), response.body).quotes
    require(options.size == 1) { "expected one vault quote" }
    journal("$label-quote", options.single().quoteId)
    return options.single()
}

private suspend fun acceptQuote(runtime: LiveRuntime, quote: QuoteOption): TermsSignatureResponseBody {
    val response = postEnvelope(runtime, "/v1/service/deals/sign", MessageTypes.DEAL_PROPOSAL, AcceptQuoteBody(quote.quoteId), "accept")
    val accepted = Json.decodeFromJsonElement(TermsSignatureResponseBody.serializer(), response.body)
    journal("accepted-deal", accepted.dealId)
    return accepted
}

private suspend fun waitCertificate(runtime: LiveRuntime, dealId: String): DealCertificate {
    repeat(600) {
        runtime.work()
        if (runtime.application.dealStatus(dealId).confirmedState == "ACTIVE") {
            val certificate = getJson<DealCertificate>(runtime, "/v1/service/deals/$dealId/certificate")
            journal("commit-confirmed", dealId)
            return certificate
        }
        delay(1_000)
    }
    error("commit was not confirmed for $dealId")
}

private suspend fun paySource(runtime: LiveRuntime, certificate: DealCertificate) {
    val txid = runtime.moneroWallet.transfer(certificate.serviceDepositAddress, 250_000_000_000L)
    journal("source-payment", txid)
    val inclusion = waitMonero(runtime, txid, 2)
    val proof = runtime.moneroWallet.getTxProof(txid, certificate.serviceDepositAddress, ProofMessage.proofMessage(certificate.dealId.hexToBytes()))
    val response = postEnvelope(runtime, "/v1/service/proofs", MessageTypes.PAYMENT_STAMP_REQUEST, PaymentProofBody(
        certificate.dealId, 0, certificate.serviceDepositAddress, txid, 0, proof,
    ), "source-proof")
    journal("source-proof-submitted", "$txid:$inclusion:${response.body}")
}

private suspend fun payDestination(runtime: LiveRuntime, certificate: DealCertificate) {
    val txid = runtime.sepoliaWallet.transferToken(LiveRuntime.USDT_CONTRACT, certificate.receivingAddress, BigInteger.valueOf(100_000_000))
    journal("destination-payment", txid)
    val inclusion = runtime.sepoliaWallet.waitForTransaction(txid, 2)
    val transaction = runtime.sepoliaRpc.transaction(txid) ?: error("missing Sepolia receipt")
    val log = transaction.logs.single {
        it.contractAddress == LiveRuntime.USDT_CONTRACT.removePrefix("0x") && it.recipient == certificate.receivingAddress.removePrefix("0x") && it.amount == 100_000_000uL
    }
    val response = postEnvelope(runtime, "/v1/service/proofs", MessageTypes.PAYMENT_STAMP_REQUEST, PaymentProofBody(
        certificate.dealId, 1, certificate.receivingAddress, txid, log.logIndex, null,
    ), "destination-proof")
    journal("destination-proof-submitted", "$txid:$inclusion:${response.body}")
}

private suspend fun waitDealState(runtime: LiveRuntime, dealId: String, expected: String): DealStatusResponse {
    repeat(600) {
        val status = runtime.application.dealStatus(dealId)
        if (status.confirmedState == expected) {
            journal("deal-state", "$dealId:$expected")
            return status
        }
        runtime.work()
        delay(1_000)
    }
    error("deal $dealId did not reach $expected")
}

private suspend fun waitHeight(runtime: LiveRuntime, target: Long) {
    repeat(600) {
        if (runtime.deployment.node.fullHeight() > target) return
        runtime.work()
        delay(1_000)
    }
    error("height did not exceed $target")
}

private suspend fun requestAction(runtime: LiveRuntime, dealId: String, action: String) {
    val response = postEnvelope(runtime, "/v1/service/deals/$dealId/actions", ServiceRequestHandler.SERVICE_ACTION_REQUEST,
        ServiceActionRequestBody(dealId, action), "action")
    journal("action-requested", "$dealId:$action:${response.body}")
}

private suspend fun waitMonero(runtime: LiveRuntime, txid: String, confirmations: Long): Long {
    repeat(600) {
        val tx = runtime.moneroDaemon.getTransactions(listOf(txid)).firstOrNull()
        val height = tx?.blockHeight
        if (height != null && runtime.moneroDaemon.getInfo().height - height + 1 >= confirmations) return height
        delay(3_000)
    }
    error("Monero payment was not confirmed: $txid")
}

private suspend fun dissolve(deployment: LiveDeployment) {
    listOf(deployment.moneroDirectory, deployment.sepoliaDirectory).forEach { directory ->
        val basis = BasisDriver(directory, deployment.node, RosenNodeChainGateway(deployment.node), deployment.manifest(directory), deployment.contracts(directory), fundingAddress, operatorAddresses)
        val manifest = deployment.manifest(directory)
        val tracker = basis.tracker()
        val poolId = tracker.token(0).id
        val permits = deployment.node.getJson("/blockchain/box/unspent/byTokenId/${tracker.byteLists(9)[0].toHex()}?limit=100").jsonArray
            .map { RosenNodeChainGateway(deployment.node).parseBox(it.jsonObject, it.jsonObject["transactionId"]?.jsonPrimitive?.content ?: "") }
            .filter { it.scriptHash == manifest.permitScriptHash && it.bytes(5).contentEquals(poolId.hexToBytes()) }
            .sortedBy { it.long(6).toInt() }
        require(permits.size == 8)
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolId] = TrackedPool(tracker, permits.mapIndexed { index, permit -> index to permit }.toMap().toMutableMap())
        indexer.registerActionGenesis(basis.action(manifest.dissolveActionNft), manifest.dissolveActionNft)
        val quorum = basis.quorum(RosenProtocol.dissolveMessage(poolId.hexToBytes(), tracker.id.hexToBytes()))
        val funding = basis.funding()
        val transaction = RosenTransactionFactory.dissolvePool(indexer, poolId, funding, quorum, "live-dissolve-$poolId", deployment.node.fullHeight() + 1)
        val operatorTrees = tracker.byteLists(4).associate { key ->
            val tree = SigmaBridge.p2pkTree(key)
            SigmaBridge.blake2b256(tree.bytes()).toHex() to tree
        }
        val signed = basis.execute("dissolve", transaction, funding, false,
            types = mapOf(0 to RosenContextTypes(byteVariables = setOf(0))), additionalTrees = operatorTrees)
        val txid = signed.getValue("id").jsonPrimitive.content
        deployment.waitErgo(txid)
        basis.verifyDissolution(signed, tracker, permits)
        journal("pool-dissolved", "$poolId:$txid")
    }
}

private suspend fun verify(deployment: LiveDeployment) {
    val report = root.resolve("verification.json")
    val descriptor = deployment.descriptor()
    val vault = BasisDriver(deployment.vaultDirectory, deployment.node, RosenNodeChainGateway(deployment.node), deployment.manifest(deployment.moneroDirectory), deployment.contracts(deployment.moneroDirectory), fundingAddress, operatorAddresses).vault()
    val summary = buildJsonObject {
        put("deploymentId", JsonPrimitive(descriptor.deploymentId))
        put("timing", Json.encodeToJsonElement(descriptor.manifest.timing))
        put("moneroPoolNft", JsonPrimitive(descriptor.pools[0].poolNftId))
        put("sepoliaPoolNft", JsonPrimitive(descriptor.pools[1].poolNftId))
        put("vaultNft", JsonPrimitive(descriptor.vault.vaultNftId))
        put("vaultOutstanding", JsonPrimitive(vault.longs(8)[0]))
        put("vaultCollateral", JsonPrimitive(vault.token(1).amount))
        put("vaultDealTokens", JsonPrimitive(vault.token(2).amount))
        put("journal", JsonPrimitive(root.resolve("journal.json").path))
        put("apiJournal", JsonPrimitive(apiJournal.path))
    }
    report.writeText(summary.toString())
    println(report.path)
}

private suspend fun withRuntime(deployment: LiveDeployment, block: suspend (LiveRuntime) -> Unit) {
    val moneroDaemon = HttpMoneroDaemonRpc("http://127.0.0.1:18081", http)
    val moneroWallet = HttpMoneroWalletRpc("http://127.0.0.1:18082", http)
    val sepoliaSecret = BigInteger(System.getenv("SEPOLIA_PRIVATE_KEY") ?: error("SEPOLIA_PRIVATE_KEY is required"), 16)
    val sepoliaWallet = SepoliaWallet(sepoliaSecret, JsonRpcHttpClient(System.getenv("ETHEREUM_RPC_URL") ?: "http://127.0.0.1:8545", http))
    val owner = BasisDriver(deployment.moneroDirectory, deployment.node, RosenNodeChainGateway(deployment.node), deployment.manifest(deployment.moneroDirectory), deployment.contracts(deployment.moneroDirectory), fundingAddress, operatorAddresses).secret(fundingAddress)
    val runtime = LiveRuntime(root, deployment, "jdbc:postgresql://127.0.0.1:55432/postgres", moneroDaemon, moneroWallet,
        EthereumHttpRpc(System.getenv("ETHEREUM_RPC_URL") ?: "http://127.0.0.1:8545", http), owner, sepoliaWallet.address)
    runtime.sepoliaWallet = sepoliaWallet
    runtime.moneroDaemon = moneroDaemon
    runtime.moneroWallet = moneroWallet
    runtime.deployment = deployment
    val usdtBalance = sepoliaWallet.tokenBalance(LiveRuntime.USDT_CONTRACT)
    if (usdtBalance < BigInteger.valueOf(100_000_000)) {
        val faucetTx = sepoliaWallet.giveMeTokens(LiveRuntime.USDT_CONTRACT, BigInteger.valueOf(100_000_000))
        sepoliaWallet.waitForTransaction(faucetTx, 1)
        journal("sepolia-faucet", faucetTx)
    }
    journal("sepolia-service-address", sepoliaWallet.address)
    runtime.start()
    try {
        block(runtime)
    } finally {
        runtime.close()
    }
}

private suspend fun postEnvelope(runtime: LiveRuntime, path: String, type: String, body: Any, label: String): ProtocolEnvelope {
    val deploymentId = runtime.application.catalog().deploymentId
    val requestId = randomId()
    val traceId = randomId()
    val jsonBody = when (body) {
        is QuoteRequestBody -> Json.encodeToJsonElement(body)
        is AcceptQuoteBody -> Json.encodeToJsonElement(body)
        is PaymentProofBody -> Json.encodeToJsonElement(body)
        is ServiceActionRequestBody -> Json.encodeToJsonElement(body)
        else -> error("unsupported body")
    }.jsonObject
    val envelope = ProtocolEnvelope.create(deploymentId, traceId, requestId, type, jsonBody, "live-canary", System.currentTimeMillis() / 1000,
        System.currentTimeMillis() / 1000 + 300)
    val response = http.post(runtime.apiUrl + path) {
        header("Authorization", "Bearer ${LiveRuntime.WRITE_TOKEN}")
        contentType(ContentType.Application.Json)
        setBody(envelope)
    }
    val text = response.bodyAsText()
    apiJournal.parentFile.mkdirs()
    apiJournal.appendText(JsonObject(mapOf(
        "label" to JsonPrimitive(label), "path" to JsonPrimitive(path), "requestId" to JsonPrimitive(requestId), "traceId" to JsonPrimitive(traceId),
        "status" to JsonPrimitive(response.status.value), "response" to JsonPrimitive(text),
    )).toString() + "\n")
    return Json.decodeFromString(ProtocolEnvelope.serializer(), text)
}

private suspend inline fun <reified T> getJson(runtime: LiveRuntime, path: String): T {
    val response = http.get(runtime.apiUrl + path) { header("Authorization", "Bearer ${LiveRuntime.READ_TOKEN}") }
    val text = response.bodyAsText()
    apiJournal.appendText(JsonObject(mapOf("path" to JsonPrimitive(path), "status" to JsonPrimitive(response.status.value), "response" to JsonPrimitive(text))).toString() + "\n")
    return Json.decodeFromString(text)
}

private fun randomId() = Blake2b256.digest(java.security.SecureRandom().generateSeed(32)).toHex()
private fun journal(name: String, value: String) {
    apiJournal.parentFile.mkdirs()
    apiJournal.appendText(JsonObject(mapOf("event" to JsonPrimitive(name), "value" to JsonPrimitive(value))).toString() + "\n")
}
