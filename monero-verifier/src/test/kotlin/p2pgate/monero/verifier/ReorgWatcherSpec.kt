package p2pgate.monero.verifier

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** §7.1.9: reorg handling (§4.4) against a mocked daemon. */
class ReorgWatcherSpec {

    private val txid = "9e".repeat(32)
    private val proof = "InV2ProofStringForTestsOnly"

    @Test
    fun `7_1_9 a changed canonical block at the inclusion height reorgs the entry and no attestation posts`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        val inclusion = 1_995L
        h.daemon.txs[txid] = DaemonTx(txid, inclusion, inPool = false)
        h.daemon.headers[inclusion] = DaemonBlockHeader(inclusion, "ef".repeat(32))

        val pending = h.pipeline.attest(dealId, txid, proof)
        assertIs<Pipeline.AttestOutcome.Pending>(pending)
        assertEquals(WatchStatus.CONFIRMING, h.store.find(dealId)!!.status)

        // The block at the inclusion height is replaced by a different hash.
        h.daemon.headers[inclusion] = DaemonBlockHeader(inclusion, "77".repeat(32))
        val watcher = ReorgWatcher(h.daemon, h.store, h.log)
        watcher.checkOnce()

        val entry = h.store.find(dealId)!!
        assertEquals(WatchStatus.REORGED, entry.status)
        assertTrue(h.chain.broadcasted.isEmpty(), "no attestation may be posted")
        assertTrue(h.log.lines.any { it.contains(dealId) })
    }

    @Test
    fun `a reorg of a POSTED attestation raises an alert`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        val inclusion = 1_990L
        h.daemon.txs[txid] = DaemonTx(txid, inclusion, inPool = false)
        h.daemon.headers[inclusion] = DaemonBlockHeader(inclusion, "ef".repeat(32))
        assertIs<Pipeline.AttestOutcome.Posted>(h.pipeline.attest(dealId, txid, proof))
        assertEquals(WatchStatus.POSTED, h.store.find(dealId)!!.status)

        h.daemon.headers[inclusion] = DaemonBlockHeader(inclusion, "77".repeat(32))
        ReorgWatcher(h.daemon, h.store, h.log).checkOnce()

        assertEquals(WatchStatus.REORGED, h.store.find(dealId)!!.status)
        assertTrue(h.log.lines.any { it.contains("REORG") && it.contains(dealId) })
    }

    @Test
    fun `an unchanged canonical chain leaves entries alone`() = runBlocking {
        val h = PipelineHarness()
        val dealId = h.registerValid()
        val inclusion = 1_995L
        h.daemon.txs[txid] = DaemonTx(txid, inclusion, inPool = false)
        h.daemon.headers[inclusion] = DaemonBlockHeader(inclusion, "ef".repeat(32))
        assertIs<Pipeline.AttestOutcome.Pending>(h.pipeline.attest(dealId, txid, proof))

        ReorgWatcher(h.daemon, h.store, h.log).checkOnce()
        assertEquals(WatchStatus.CONFIRMING, h.store.find(dealId)!!.status)
    }
}
