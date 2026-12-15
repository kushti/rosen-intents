package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.IdentityCertificates
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.toHex

class CatalogEventsTest {
    @Test
    fun `catalog certificate and replacement are chain bound`() {
        val protocolSecret = BigInteger.ONE
        val nostrSecret = BigInteger.TWO
        val deployment = ByteArray(32) { 1 }
        val objectId = ByteArray(32) { 2 }
        val pubkey = Bip340.publicKey(nostrSecret)
        val catalog = RosenCatalog(deployment.toHex(), objectId.toHex(), pubkey.toHex(), IdentityCertificates.issueNostr(protocolSecret, deployment, pubkey, 1000).toHex(), "1000", listOf("wss://one", "wss://two"))
        val first = NostrEvent.sign(nostrSecret, 100, RosenEventKinds.VAULT_CATALOG, listOf(listOf("d", catalog.objectId)), Json.encodeToString(RosenCatalog.serializer(), catalog))
        val book = CatalogBook()
        assertTrue(book.accept(first, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(protocolSecret), deployment, objectId, 100))
        assertFalse(book.accept(first, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(protocolSecret), deployment, objectId, 100))
        val newer = NostrEvent.sign(nostrSecret, 101, RosenEventKinds.VAULT_CATALOG, listOf(listOf("d", catalog.objectId)), Json.encodeToString(RosenCatalog.serializer(), catalog))
        assertTrue(book.accept(newer, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(protocolSecret), deployment, objectId, 100))
        assertEquals(catalog, book.current(RosenEventKinds.VAULT_CATALOG, objectId, 100))
        assertFalse(book.accept(newer, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(BigInteger.valueOf(3)), deployment, objectId, 100))
    }

    @Test
    fun `same timestamp catalog replacement selects lowest event id`() {
        val protocolSecret = BigInteger.ONE
        val nostrSecret = BigInteger.TWO
        val deployment = ByteArray(32) { 1 }
        val objectId = ByteArray(32) { 2 }
        val pubkey = Bip340.publicKey(nostrSecret)
        fun event(relays: List<String>): NostrEvent {
            val catalog = RosenCatalog(deployment.toHex(), objectId.toHex(), pubkey.toHex(), IdentityCertificates.issueNostr(protocolSecret, deployment, pubkey, 1000).toHex(), "1000", relays)
            return NostrEvent.sign(nostrSecret, 100, RosenEventKinds.VAULT_CATALOG, listOf(listOf("d", catalog.objectId)), Json.encodeToString(RosenCatalog.serializer(), catalog))
        }
        val events = listOf(event(listOf("wss://one", "wss://two")), event(listOf("wss://three", "wss://four"))).sortedBy { it.id }
        val lowest = events.first()
        val highest = events.last()
        val book = CatalogBook()
        assertTrue(book.accept(highest, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(protocolSecret), deployment, objectId, 100))
        assertTrue(book.accept(lowest, RosenEventKinds.VAULT_CATALOG, RosenSchnorr.publicKey(protocolSecret), deployment, objectId, 100))
        assertEquals(Json.decodeFromString(RosenCatalog.serializer(), lowest.content), book.current(RosenEventKinds.VAULT_CATALOG, objectId, 100))
    }

    @Test
    fun `evidence validates conflicting service terms and one quorum`() {
        val service = BigInteger.ONE
        val operators = List(8) { BigInteger.valueOf(it + 2L) }
        val pool = ByteArray(32) { 2 }
        fun terms(amount: Long) = RosenDealTerms(
            ByteArray(32) { 1 }, 7, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 7 },
            amount, 2, ByteArray(32) { 22 }, ByteArray(32) { 3 }, 95_000, 100, pool, pool, 10_000, 2_000_000,
        )
        val first = terms(100_000)
        val second = terms(100_001)
        val message = RosenProtocol.preDealMessage(pool, first.dealId)
        val stamps = operators.take(5).mapIndexed { index, secret ->
            PreDealStamp("04".repeat(32), pool.toHex(), first.vaultId.toHex(), "7", first.dealId.toHex(), index, RosenSchnorr.sign(secret, message).toHex(), "1000")
        }
        val evidence = EquivocationEvidence(
            "04".repeat(32), first.vaultId.toHex(), "7", pool.toHex(), first.encode().toHex(), second.encode().toHex(),
            RosenSchnorr.sign(service, RosenProtocol.serviceMessage(first.encode())).toHex(),
            RosenSchnorr.sign(service, RosenProtocol.serviceMessage(second.encode())).toHex(), stamps,
        )
        val event = EvidenceEvents.publish(BigInteger.TWO, 100, evidence)
        assertTrue(EvidenceEvents.validate(event, 1_000_000, RosenSchnorr.publicKey(service), pool, operators.map(RosenSchnorr::publicKey)))
        assertFalse(EvidenceEvents.validate(event.copy(content = event.content.replace(first.encode().toHex(), second.encode().toHex())), 1_000_000, RosenSchnorr.publicKey(service), pool, operators.map(RosenSchnorr::publicKey)))
    }
}
