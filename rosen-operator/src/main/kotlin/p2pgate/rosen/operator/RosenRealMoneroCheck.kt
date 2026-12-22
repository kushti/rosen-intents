package p2pgate.rosen.operator

import java.io.File
import java.math.BigInteger
import io.ktor.client.HttpClient
import org.ergoplatform.appkit.Address
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.Event
import p2pgate.monero.Network
import p2pgate.monero.ProofMessage
import p2pgate.monero.verifier.*
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

fun main(args: Array<String>) = runBlocking {
    require(args.size == 4) { "usage: RosenRealMoneroCheck <daemon-url> <wallet-url> <proof-json> <output-directory>" }
    val daemonUrl = args[0]
    val walletUrl = args[1]
    val proofFile = File(args[2])
    val output = File(args[3]).absoluteFile
    val proof = Json.parseToJsonElement(proofFile.readText()).jsonObject
    val txid = proof.getValue("txid").jsonPrimitive.content
    val address = proof.getValue("address").jsonPrimitive.content
    val amount = proof.getValue("amountPiconero").jsonPrimitive.long
    val inclusionHeight = proof.getValue("inclusionHeight").jsonPrimitive.long
    val signature = proof.getValue("signature").jsonPrimitive.content
    val poolNft = output.resolve("assets.json").let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("RosenPoolTestNFT").jsonObject.getValue("tokenId").jsonPrimitive.content }
    val vaultNft = output.resolve("vault-assets.json").let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("vaultNft").jsonObject.getValue("tokenId").jsonPrimitive.content }
    val disputeToken = output.resolve("assets.json").let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("RosenDisputeToken").jsonObject.getValue("tokenId").jsonPrimitive.content }
    val operatorToken = output.resolve("assets.json").let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("RosenOperatorToken").jsonObject.getValue("tokenId").jsonPrimitive.content }
    val testRsn = output.resolve("test-rsn.json").let { Json.parseToJsonElement(it.readText()).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val actionAssets = Json.parseToJsonElement(output.resolve("action-assets.json").readText()).jsonObject
    val actionIds = listOf("admit", "sourceReport", "openDispute", "serviceMerge", "noDealMerge", "userPayout", "dissolve")
        .map { actionAssets.getValue(it).jsonObject.getValue("tokenId").jsonPrimitive.content }
    val fundingAddress = "9eh9WDsRAsujyFx4x7YeSoxrLCqmhuQihDwgsWVqEuXte7QJRCU"
    val manifest = liveManifest(poolNft, disputeToken, operatorToken, testRsn, fundingAddress, actionIds)
    val addressInfo = p2pgate.monero.MoneroAddress.decodeAddress(address)
    val depositCommitment = RosenMonero.addressCommitment(addressInfo, RosenMonero.AddressField.SERVICE_DEPOSIT, vaultNft.hexToBytes(), 0, amount)
    val receivingCommitment = RosenMonero.addressCommitment(addressInfo, RosenMonero.AddressField.RECEIVING, vaultNft.hexToBytes(), 0, amount)
    val backupHash = SigmaBridge.blake2b256(Address.create(fundingAddress).ergoAddress.script().bytes()).toHex()
    val terms = RosenDealTerms(
        vaultNft.hexToBytes(), 0, 1, ByteArray(32) { 1 }, depositCommitment, depositCommitment, backupHash.hexToBytes(),
        amount, 1, ByteArray(32) { 2 }, receivingCommitment, amount, 100, poolNft.hexToBytes(), poolNft.hexToBytes(), 10_000, manifest.disputeMinNanoErg * 2,
    )
    val indexer = RosenIndexer(manifest)
    val deal = RosenBox(
        "real-monero-deal", manifest.dealScriptHash, 8_000_000, 1939307,
        listOf(RosenToken("00".repeat(32), 1), RosenToken("01".repeat(32), 10_000)),
        mapOf(
            4 to BytesValue(terms.dealId), 5 to BytesValue(backupHash.hexToBytes()),
            6 to BytesListValue(listOf(vaultNft.hexToBytes(), poolNft.hexToBytes(), poolNft.hexToBytes(), poolNft.hexToBytes(), manifest.uiRecipientHash)),
            7 to LongsValue(listOf(0, 10_000, 1939307, 0, 0, manifest.disputeMinNanoErg * 2, 0)), 8 to BytesValue(ByteArray(0)),
        ),
    )
    indexer.deals[terms.dealId.toHex()] = TrackedDeal(deal)
    val store = InMemoryRosenWatchStore()
    val daemon = HttpMoneroDaemonRpc(daemonUrl, HttpClient())
    val wallet = HttpMoneroWalletRpc(walletUrl, HttpClient())
    val signer = RosenPaymentSigner { request ->
        val signature = RosenSchnorr.sign(BigInteger.ONE, RosenProtocol.paymentMessage(poolNft.hexToBytes(), request.dealId, request.reportKind, request.eventDigest, request.reportHeight)
        )
        OperatorResult.Accepted(PaymentStamp(manifest.deploymentId.toHex(), poolNft, request.dealId.toHex(), request.reportKind, request.eventDigest.toHex(), request.reportHeight.toString(), 0, signature.toHex()))
    }
    val pipeline = RosenMoneroPipeline(indexer, store, daemon, wallet, signer, Network.TESTNET, 5, Slf4jEventLog("RealMoneroCheck"))
    val now = System.currentTimeMillis() / 1000
    when (val registration = pipeline.register(terms.encode(), address, 0, now + 86_400, null, now)) {
        is RosenMoneroPipeline.RegisterResult.Registered -> Unit
        is RosenMoneroPipeline.RegisterResult.Invalid -> error("Monero registration rejected: ${registration.field}")
        RosenMoneroPipeline.RegisterResult.Conflict -> error("Monero registration conflict")
    }
    val outcome = pipeline.attest(terms.dealId.toHex(), txid, signature, inclusionHeight, inclusionHeight, now)
    val accepted = outcome as? RosenMoneroPipeline.AttestOutcome.Accepted ?: error("Monero attestation failed: $outcome")
    val eventBytes = Event.eventBytes(addressInfo, 1, 1, terms.dealId, txid.hexToBytes(), amount.toULong(), inclusionHeight.toULong())
    val eventDigest = Event.eventId(eventBytes)
    require(accepted.stamp.eventDigest == eventDigest.toHex())
    require(accepted.stamp.reportKind == 0)
    require(accepted.stamp.dealId == terms.dealId.toHex())
    require(accepted.stamp.signature.isNotEmpty())
    output.resolve("real-monero-check.json").writeText(JsonObject(mapOf(
        "dealId" to JsonPrimitive(terms.dealId.toHex()),
        "eventDigest" to JsonPrimitive(eventDigest.toHex()),
        "reportKind" to JsonPrimitive(0),
        "status" to JsonPrimitive("accepted"),
        "receivedPiconero" to JsonPrimitive(amount),
        "inclusionHeight" to JsonPrimitive(inclusionHeight),
        "signatureValid" to JsonPrimitive(true),
    )).toString())
    println("accepted ${terms.dealId.toHex()} ${eventDigest.toHex()}")
}
