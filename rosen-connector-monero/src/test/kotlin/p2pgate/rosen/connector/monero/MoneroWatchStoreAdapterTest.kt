package p2pgate.rosen.connector.monero

import kotlin.test.Test
import kotlin.test.assertEquals
import p2pgate.monero.verifier.RosenWatchEntry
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
}
