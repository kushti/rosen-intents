package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import p2pgate.rosen.trace.TraceHtml
import p2pgate.rosen.trace.exportJsonl

class RosenProtocolEndToEndSpec {
    @Test
    fun `encrypted pre-deal commit and Monero settlement form one traced lifecycle`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            val commit = harness.commit()
            assertTrue(commit.outputs[1].bytes(4).contentEquals(harness.terms.dealId))
            assertEquals(harness.terms.nonce, harness.currentDeal().longs(7)[0])

            val source = harness.payment(reportKind = 0, txid = "9e".repeat(32))
            val sourceTransaction = harness.env.withRealBoxIds(RosenTransactionFactory.sourceReport(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), source.stamps.first().eventDigest.hexToBytes(),
                1000, source.quorum, "sourceReport", 1001, harness.traceSink,
            ))
            assertTrue(harness.env.verifyAction(harness.env.sourceTree(), 2, sourceTransaction, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
            assertTrue(harness.env.indexer.apply(sourceTransaction))
            assertEquals(1L, harness.currentDeal().longs(7)[3])

            val destination = harness.payment(reportKind = 1, txid = "8e".repeat(32))
            val merge = harness.env.withRealBoxIds(RosenTransactionFactory.serviceMerge(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), destination.stamps.first().eventDigest.hexToBytes(),
                1000, destination.quorum, "serviceMerge", 1002, harness.traceSink,
            ))
            assertTrue(harness.env.verifyServiceMerge(merge))
            assertTrue(harness.env.indexer.apply(merge))
            assertTrue(harness.env.indexer.deals.isEmpty())
            assertEquals(100_000L, harness.env.indexer.vaults.values.single().box.longs(8)[0])

            val flow = assertNotNull(harness.traceStore.load(harness.traceId))
            assertEquals(listOf(harness.traceId), harness.traceStore.traceIds())
            assertEquals(8, flow.messages.keys.count { it.messageType == "PreDealStampRequest" && it.transport == TraceTransport.WORKER })
            assertEquals(8, flow.messages.keys.count { it.messageType == "NostrEvent:7100" })
            assertEquals(10, flow.messages.keys.count { it.messageType == "PaymentStampRequest" && it.transport == TraceTransport.WORKER })
            assertEquals(10, flow.messages.keys.count { it.messageType == "NostrEvent:7101" })
            val privateWraps = flow.messages.filterKeys { it.messageType == "NostrEvent:21059" }
            assertEquals(8, privateWraps.size)
            assertTrue(privateWraps.keys.all { it.encrypted && it.payload == null && it.traceId == harness.traceId })
            assertEquals(setOf("commit", "sourceReport", "serviceMerge"), flow.messages.keys.filter { it.messageType == "ErgoTransaction" }.map { it.protocolObjectId }.toSet())
            assertTrue(flow.messages.keys.any { it.messageType == MessageTypes.DEAL_PROPOSAL && it.transport == TraceTransport.HTTPS })
            assertTrue(flow.messages.keys.any { it.messageType == MessageTypes.SERVICE_TERMS_SIGNATURE && it.transport == TraceTransport.HTTPS })

            val export = flow.exportJsonl()
            assertTrue((source.eventIds + destination.eventIds).all(export::contains))
            assertTrue(!export.contains(TEST_MONERO_ADDRESS) && !export.contains("proof-for-tests"))
            assertTrue(!export.contains("9e".repeat(32)) && !export.contains("8e".repeat(32)))
            val html = TraceHtml.flow(flow)
            assertTrue(html.contains("commit") && html.contains("sourceReport") && html.contains("serviceMerge"))
        }
    }
}
