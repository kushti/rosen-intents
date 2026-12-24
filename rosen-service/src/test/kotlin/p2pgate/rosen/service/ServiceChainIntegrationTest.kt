package p2pgate.rosen.service

import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.connector.firo.FiroEvidenceRpc
import p2pgate.rosen.connector.firo.FiroTransaction
import p2pgate.rosen.connector.parano1d.Parano1dAddress
import p2pgate.rosen.connector.parano1d.Parano1dEvidenceConnector
import p2pgate.rosen.connector.parano1d.Parano1dEvidenceRpc
import p2pgate.rosen.connector.parano1d.Parano1dOutput
import p2pgate.rosen.connector.parano1d.Parano1dReceipt
import p2pgate.rosen.connector.parano1d.Parano1dReceiptSummary
import p2pgate.rosen.connector.parano1d.Parano1dWalletRpc
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.offchain.BytesListValue
import p2pgate.rosen.offchain.BytesValue
import p2pgate.rosen.offchain.LongsValue
import p2pgate.rosen.offchain.OperatorResult
import p2pgate.rosen.offchain.PaymentRequest
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.TrackedDeal
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger
import p2pgate.rosen.offchain.nostr.RelayTransport
import p2pgate.rosen.offchain.nostr.RosenCatalog
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.operator.InMemoryOperatorStore
import p2pgate.rosen.operator.OperatorNostrWorker
import p2pgate.rosen.operator.OperatorRole
import p2pgate.rosen.operator.OperatorRuntimeState

class ServiceChainIntegrationTest {
    @Test
    fun `Firo quote commitments use the validated transparent script`() = runTest {
        val script = "76a914000000000000000000000000000000000000000088ac"
        val provider = DefaultAddressProvider(
            mapOf(7 to "firo"), p2pgate.monero.Network.MAINNET,
            firoRpc = FakeFiroAddressRpc(script),
        )
        val vault = ByteArray(32) { 1 }
        val expected = ChainRecipient.commitment("firo", 7, 1, vault, 4, script.hexToBytes(), 100_000)
        assertTrue(expected.contentEquals(provider.commitment(7, 1, "transparent-address", vault, 4, 100_000)))
    }

    @Test
    fun `Parano1d acceptance persists fresh addresses and idempotent retry does not allocate`() = runTest {
        val indexer = serviceTestIndexer()
        serviceAddVault(indexer)
        val store = InMemoryServiceStore()
        val wallet = FakeParano1dWallet()
        val rpc = FakeParano1dAddressRpc()
        val provider = DefaultAddressProvider(
            mapOf(8 to "parano1d", 4 to "ergo"), p2pgate.monero.Network.MAINNET,
            parano1dRpc = rpc, parano1dWallet = wallet, configuredDeposits = mapOf(8 to "o1static"),
        )
        val native = "00".repeat(32)
        val policy = StaticQuotePolicy(listOf(QuotePairPolicy(
            8, native, 4, "bb".repeat(32), 1, 1, 10_000, 1, 1_000_000,
        )))
        val service = serviceApplication(
            store, indexer, vaultIds = listOf(serviceVault, serviceSecondVault),
            addressProvider = provider, quotePolicy = policy,
        )
        val request = serviceQuoteRequest().copy(sourceChain = 8, sourceAsset = native, sourceAddress = "o1payer")
        val options = service.quote("bot", "11".repeat(32), request).quotes
        assertEquals(2, options.size)
        val first = service.acceptQuote("bot", AcceptQuoteBody(options.single { it.vaultId == serviceVault }.quoteId))
        val firstAgain = service.acceptQuote("bot", AcceptQuoteBody(options.single { it.vaultId == serviceVault }.quoteId))
        assertEquals(first.dealId, firstAgain.dealId)
        assertEquals(1, wallet.calls)
        val second = service.acceptQuote("bot", AcceptQuoteBody(options.single { it.vaultId == serviceSecondVault }.quoteId))
        assertEquals(2, wallet.calls)
        assertEquals(setOf("o1fresh1", "o1fresh2"), setOf(
            store.deal(first.dealId)?.serviceDepositAddress,
            store.deal(second.dealId)?.serviceDepositAddress,
        ))
    }

    @Test
    fun `maximum Parano1d receipt travels from service to operator before one signature`() = runTest {
        val indexer = serviceTestIndexer()
        val store = InMemoryServiceStore()
        val wallet = FakeParano1dWallet()
        val rpc = FakeParano1dAddressRpc()
        val provider = DefaultAddressProvider(
            mapOf(8 to "parano1d", 4 to "ergo"), p2pgate.monero.Network.MAINNET,
            parano1dRpc = rpc, parano1dWallet = wallet,
        )
        val native = "00".repeat(32)
        val policy = StaticQuotePolicy(listOf(QuotePairPolicy(
            8, native, 4, "bb".repeat(32), 1, 1, 10_000, 1, 1_000_000,
        )))
        val service = serviceApplication(store, indexer, addressProvider = provider, quotePolicy = policy)
        val request = serviceQuoteRequest().copy(sourceChain = 8, sourceAsset = native, sourceAddress = "o1payer")
        val option = service.quote("bot", "11".repeat(32), request).quotes.single()
        val accepted = service.acceptQuote("bot", AcceptQuoteBody(option.quoteId))
        val record = store.deal(accepted.dealId)!!
        val terms = RosenDealTerms.decode(record.encodedTerms.hexToBytes(), 1_000_000, 10_000)
        indexer.deals[terms.dealId.toHex()] = TrackedDeal(RosenBox(
            terms.dealId.toHex(), serviceTestManifest().dealScriptHash, 5_000_000, 100, emptyList(),
            mapOf(
                4 to BytesValue(terms.dealId),
                6 to BytesListValue(listOf(terms.vaultId, terms.sourcePoolId, terms.destinationPoolId, terms.sourcePoolId, terms.sourcePoolId)),
                7 to LongsValue(listOf(0, 100_000, 400, 0, 400, 2_000_000, 0)),
            ),
        ))

        val relay = CaptureRelay()
        val gateway = NostrGateway(listOf(relay)) { _, _ -> }
        val serviceWorker = ServiceNostrWorker(
            listOf(relay), gateway, BigInteger.valueOf(3000), serviceOwner, store, indexer, ServiceRuntimeState(1),
            onPreDealReady = {}, onPaymentReady = { _, _, _, _ -> }, clockSeconds = { 100 },
        )
        val recipientSecrets = (0 until 8).map { BigInteger.valueOf(5_000L + it) }
        recipientSecrets.forEachIndexed { index, secret ->
            val catalog = RosenCatalog(
                serviceTestManifest().deploymentId.toHex(), serviceSourcePool, Bip340.publicKey(secret).toHex(), "certificate",
                "1000", listOf("wss://one", "wss://two"), operatorIndex = index,
            )
            store.upsertOperatorCatalog(OperatorCatalogRecord(serviceSourcePool, index, catalog))
        }
        val txid = "ab".repeat(32)
        rpc.receipt = Parano1dReceipt(
            true, true, true,
            Parano1dReceiptSummary(txid, 100, listOf(Parano1dOutput(record.serviceDepositAddress, 1_000_000uL))),
        )
        val proof = "ab".repeat(128 * 1024)
        val payment = PaymentProofBody(record.dealId, 0, record.serviceDepositAddress, txid, 0, proof)
        assertEquals(8, serviceWorker.fanOutPayment(record, payment, 100, 100))

        val signer = CountingSigner()
        val watchStore = InMemoryEvidenceWatchStore()
        val connector = Parano1dEvidenceConnector(8, "mainnet", indexer, watchStore, signer, 18, rpc)
        val evidence = EvidenceCoordinator(listOf(connector), watchStore, serviceTestManifest().disputeMinNanoErg)
        val operatorStore = InMemoryOperatorStore()
        val operatorSecret = recipientSecrets[0]
        val runtime = OperatorRuntimeState(
            serviceTestManifest().deploymentId.toHex(), serviceSourcePool, 0, setOf(OperatorRole.SOURCE), false, 0,
        )
        val operatorWorker = OperatorNostrWorker(
            emptyList(), gateway, PrivateNostrMessenger(gateway, operatorSecret), operatorSecret,
            operatorStore, runtime, indexer, null, evidence,
        )
        val recipient = Bip340.publicKey(operatorSecret).toHex()
        val wraps = relay.events.filter { event -> event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == recipient } }
        assertEquals(11, wraps.size)
        operatorWorker.onEvent(wraps.first())
        assertEquals(0, signer.calls)
        assertEquals(null, watchStore.find("parano1d", record.dealId, 0))

        val resubmissionStart = relay.events.size
        assertEquals(8, serviceWorker.fanOutPayment(record, payment, 100, 100))
        val restartedSigner = CountingSigner()
        val restartedWatchStore = InMemoryEvidenceWatchStore()
        val restartedEvidence = EvidenceCoordinator(listOf(
            Parano1dEvidenceConnector(8, "mainnet", indexer, restartedWatchStore, restartedSigner, 18, rpc),
        ), restartedWatchStore, serviceTestManifest().disputeMinNanoErg)
        val restartedStore = InMemoryOperatorStore()
        val restartedWorker = OperatorNostrWorker(
            emptyList(), gateway, PrivateNostrMessenger(gateway, operatorSecret), operatorSecret,
            restartedStore, runtime, indexer, null, restartedEvidence,
        )
        val resentWraps = relay.events.drop(resubmissionStart).filter { event ->
            event.tags.any { it.size >= 2 && it[0] == "p" && it[1] == recipient }
        }
        assertEquals(11, resentWraps.size)
        assertTrue(resentWraps.map { it.id }.none { it == wraps.first().id })
        resentWraps.reversed().forEachIndexed { index, wrap ->
            restartedWorker.onEvent(wrap)
            if (index < resentWraps.lastIndex) assertEquals(0, restartedSigner.calls)
        }
        assertEquals(0, signer.calls)
        assertEquals(1, restartedSigner.calls)
        assertEquals(EvidenceWatchStatus.SIGNED, restartedWatchStore.find("parano1d", record.dealId, 0)?.status)
        assertEquals("signed", restartedStore.nostrOutcome(resentWraps.first().id))
    }
}

private class CaptureRelay : RelayTransport {
    val events = mutableListOf<NostrEvent>()
    override val url = "wss://capture"
    override suspend fun publish(event: NostrEvent) { events += event }
    override fun subscribe(kinds: Set<Int>) = emptyFlow<NostrEvent>()
}

private class CountingSigner : RosenPaymentSigner {
    var calls = 0
    override fun attest(request: PaymentRequest): OperatorResult<PaymentStamp> {
        calls++
        return OperatorResult.Accepted(PaymentStamp(
            "04".repeat(32), serviceSourcePool, request.dealId.toHex(), request.reportKind,
            request.eventDigest.toHex(), request.reportHeight.toString(), 0, "00".repeat(65),
        ))
    }
}
private class FakeFiroAddressRpc(private val script: String) : FiroEvidenceRpc {
    override suspend fun validateAddress(address: String): String? = if (address == "transparent-address") script else null
    override suspend fun transaction(txid: String): FiroTransaction? = error("unused")
    override suspend fun blockAt(height: Long): ChainBlockRef? = error("unused")
    override suspend fun headHeight(): Long = error("unused")
    override suspend fun chainLocked(height: Long, hash: String): Boolean = error("unused")
}

private class FakeParano1dAddressRpc : Parano1dEvidenceRpc {
    var receipt = Parano1dReceipt(false, false, false, null)
    var head = 117L

    override suspend fun validateAddress(address: String): Parano1dAddress? =
        if (address.startsWith("o1")) Parano1dAddress(address, Blake2b256.digest(address.encodeToByteArray())) else null
    override suspend fun verifyReceipt(receiptHex: String): Parano1dReceipt = receipt
    override suspend fun blockAt(height: Long): ChainBlockRef = ChainBlockRef(height, "block-$height")
    override suspend fun headHeight(): Long = head
}

private class FakeParano1dWallet : Parano1dWalletRpc {
    var calls = 0
    override suspend fun nextAddress(): String {
        calls++
        return "o1fresh$calls"
    }
}
