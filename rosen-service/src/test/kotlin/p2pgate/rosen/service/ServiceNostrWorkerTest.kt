package p2pgate.rosen.service

import java.math.BigInteger
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.IdentityCertificates
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.RelayTransport
import p2pgate.rosen.offchain.nostr.RosenCatalog
import p2pgate.rosen.offchain.toHex

class ServiceNostrWorkerTest {
    @Test
    fun `catalog certificates and stamps are validated and deduplicated`() = runTest {
        val store = InMemoryServiceStore()
        val indexer = serviceTestIndexer()
        val application = serviceApplication(store, indexer)
        val quote = application.quote("bot", "11".repeat(32), serviceQuoteRequest()).quotes.single()
        val accepted = application.acceptQuote("bot", AcceptQuoteBody(quote.quoteId))
        val record = store.deal(accepted.dealId)!!
        var preDealReady = 0
        var paymentReady = 0
        val relay = FakeRelay()
        val gateway = NostrGateway(listOf(relay)) { _, _ -> }
        val worker = ServiceNostrWorker(
            listOf(relay), gateway, BigInteger.valueOf(3000), serviceOwner, store, indexer, ServiceRuntimeState(1),
            onPreDealReady = { preDealReady++ }, onPaymentReady = { _, _, _, _ -> paymentReady++ }, clockSeconds = { 100 },
        )
        val protocolSecret = BigInteger.valueOf(1001)
        val nostrSecret = BigInteger.valueOf(4001)
        val catalog = RosenCatalog(
            "04".repeat(32), serviceSourcePool, Bip340.publicKey(nostrSecret).toHex(),
            IdentityCertificates.issueNostr(protocolSecret, "04".repeat(32).hexToBytes(), Bip340.publicKey(nostrSecret), 1000).toHex(),
            "1000", listOf("wss://one", "wss://two"), operatorIndex = 0,
        )
        worker.onEvent(NostrEvent.sign(nostrSecret, 100, RosenEventKinds.OPERATOR_CATALOG, listOf(listOf("d", serviceSourcePool)), json.encodeToString(RosenCatalog.serializer(), catalog)))
        assertNotNull(store.operatorCatalog(serviceSourcePool, 0, 100))
        worker.onEvent(NostrEvent.sign(nostrSecret, 100, RosenEventKinds.OPERATOR_CATALOG, listOf(listOf("d", serviceSourcePool)), json.encodeToString(RosenCatalog.serializer(), catalog.copy(operatorIndex = 1))))
        assertNull(store.operatorCatalog(serviceSourcePool, 1, 100))

        repeat(5) { index ->
            val secret = BigInteger.valueOf(1001L + index)
            val nostr = BigInteger.valueOf(4001L + index)
            val stamp = PreDealStamp(
                "04".repeat(32), serviceSourcePool, serviceVault, "1", accepted.dealId, index,
                RosenSchnorr.sign(secret, RosenProtocol.preDealMessage(serviceSourcePool.hexToBytes(), accepted.dealId.hexToBytes())).toHex(), "1000",
            )
            val event = NostrEvent.sign(nostr, 100, RosenEventKinds.PRE_DEAL_STAMP, listOf(listOf("d", accepted.dealId)), json.encodeToString(PreDealStamp.serializer(), stamp))
            worker.onEvent(event)
            worker.onEvent(event)
        }
        assertEquals(5, store.preDealStamps(accepted.dealId).size)
        assertEquals(5, preDealReady)
        assertEquals(0, paymentReady)
        assertTrue(store.preDealStamps(accepted.dealId).all { it.stamp.expiry == "1000" })
    }

    private class FakeRelay : RelayTransport {
        override val url = "wss://relay"
        override suspend fun publish(event: NostrEvent) = Unit
        override fun subscribe(kinds: Set<Int>) = emptyFlow<NostrEvent>()
    }

    private companion object { val json = kotlinx.serialization.json.Json }
}
