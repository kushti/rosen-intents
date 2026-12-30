package p2pgate.rosen.connector.monero

import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.monero.verifier.RosenBindResult
import p2pgate.monero.verifier.RosenWatchEntry
import p2pgate.monero.verifier.RosenWatchPayment
import p2pgate.monero.verifier.RosenWatchStatus
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore

class MoneroWatchStoreAdapterTest {
    @Test
    fun `adapter preserves Monero watch fields and zero event index`() {
        val store = InMemoryEvidenceWatchStore()
        val adapter = MoneroWatchStoreAdapter(store)
        val entry = RosenWatchEntry(
            "01".repeat(32), byteArrayOf(1, 2), "address", 1, 100_000uL, 1000, 10,
            status = RosenWatchStatus.SIGNED, txid = "cd".repeat(32), proof = "proof",
            inclusionHeight = 100, inclusionBlockHash = "block", eventDigest = "ab".repeat(32),
        )
        adapter.register(entry)
        val restored = adapter.find(entry.dealId)!!
        assertEquals(entry.encodedTerms.toList(), restored.encodedTerms.toList())
        assertEquals(entry.status, restored.status)
        assertEquals(entry.eventDigest, restored.eventDigest)
        val txid = entry.txid!!
        assertEquals(entry.dealId, adapter.dealForTxid(txid))
        assertEquals(EventLocator(txid), store.find("monero", entry.dealId, 1)?.locator)
        assertEquals(1, adapter.byStatus(RosenWatchStatus.SIGNED).size)
        val source = entry.copy(
            reportKind = 0, address = "source-address", status = RosenWatchStatus.WATCHING,
            txid = null, proof = null, inclusionHeight = null, inclusionBlockHash = null, eventDigest = null,
        )
        adapter.register(source)
        assertEquals(0, adapter.find(entry.dealId, 0)?.reportKind)
        assertEquals(1, adapter.find(entry.dealId, 1)?.reportKind)
        assertEquals("source-address", adapter.find(entry.dealId, 0)?.address)
        assertEquals("address", adapter.find(entry.dealId, 1)?.address)
    }

    @Test
    fun `adapter binds a payment set and holds every txid and output key`() {
        val store = InMemoryEvidenceWatchStore()
        val adapter = MoneroWatchStoreAdapter(store)
        fun open(deal: String) = RosenWatchEntry(deal, byteArrayOf(1), "address", 0, 100_000uL, 1000, 10)
        fun bound(deal: String, digest: String, vararg payments: RosenWatchPayment) = open(deal).copy(
            status = RosenWatchStatus.CONFIRMING, txid = payments.first().txid, proof = payments.first().proof,
            inclusionHeight = payments.first().inclusionHeight, inclusionBlockHash = payments.first().inclusionBlockHash,
            eventDigest = digest, payments = payments.toList(),
        )
        val a = "0a".repeat(32)
        val b = "0b".repeat(32)
        adapter.register(open(a))
        adapter.register(open(b))
        val set = bound(
            a, "d1".repeat(32),
            RosenWatchPayment("11".repeat(32), "p1", 100, "block", listOf("k1"), reservesOutputs = true),
            RosenWatchPayment("22".repeat(32), "p2", 101, "other", listOf("k2"), reservesOutputs = true),
        )
        assertEquals(RosenBindResult.Bound, adapter.bind(set))
        assertEquals(set.payments, adapter.find(a, 0)?.payments)
        assertEquals(a, adapter.dealForTxid("22".repeat(32)))
        assertEquals(
            RosenBindResult.TxidTaken,
            adapter.bind(bound(b, "d2".repeat(32), RosenWatchPayment("22".repeat(32), "p", 100, "block", listOf("k3")))),
        )
        assertEquals(
            RosenBindResult.OutputKeyTaken,
            adapter.bind(bound(b, "d2".repeat(32), RosenWatchPayment("33".repeat(32), "p", 100, "block", listOf("k2")))),
        )
        // A payment that does not reserve its outputs is still checked, and holds none itself.
        val c = "0c".repeat(32)
        adapter.register(open(c))
        assertEquals(
            RosenBindResult.Bound,
            adapter.bind(bound(c, "d3".repeat(32), RosenWatchPayment("44".repeat(32), "p", 100, "block", listOf("k4")))),
        )
        assertEquals(
            RosenBindResult.Bound,
            adapter.bind(bound(b, "d2".repeat(32), RosenWatchPayment("55".repeat(32), "p", 100, "block", listOf("k4"), reservesOutputs = true))),
        )
        adapter.unbind(set)
        assertEquals(null, adapter.dealForTxid("22".repeat(32)))
        assertEquals(RosenWatchStatus.WATCHING, adapter.find(a, 0)?.status)

        // A status change goes through to the store, and a reorged binding is not released.
        assertEquals(RosenBindResult.Bound, adapter.bind(set))
        assertEquals(true, adapter.transition(set, RosenWatchStatus.REORGED))
        adapter.unbind(set)
        assertEquals(RosenWatchStatus.REORGED, adapter.find(a, 0)?.status)
        assertEquals(a, adapter.dealForTxid("22".repeat(32)))
    }
}
