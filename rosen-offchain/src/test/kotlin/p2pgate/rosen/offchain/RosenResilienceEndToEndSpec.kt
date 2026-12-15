package p2pgate.rosen.offchain

import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import p2pgate.rosen.offchain.nostr.KtorRelayTransport
import p2pgate.rosen.offchain.nostr.LocalNostrRelay
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.trace.InMemoryTraceStore

class RosenResilienceEndToEndSpec {
    @Test
    fun `relay outage duplicates disconnect and replay preserve one logical delivery`() = runBlocking {
        val firstRelay = LocalNostrRelay()
        val secondRelay = LocalNostrRelay()
        val scope = CoroutineScope(Dispatchers.IO)
        val transports = listOf(firstRelay, secondRelay).map { KtorRelayTransport(it.url, authSecret = BigInteger.ONE) }
        val offline = KtorRelayTransport("ws://127.0.0.1:1", authSecret = BigInteger.ONE)
        val traceStore = InMemoryTraceStore()
        try {
            val handled = AtomicInteger()
            val gateway = NostrGateway(transports + offline, traceSink = TraceSink { traceStore.record(it) }) { _, _ -> handled.incrementAndGet() }
            val traceId = "42".repeat(32)
            val first = NostrEvent.sign(BigInteger.ONE, 100, 7101, listOf(listOf("trace", traceId)), "first")
            val initial = gateway.publish(first)
            assertTrue(initial.getValue(offline.url).isFailure)
            assertTrue(transports.all { initial.getValue(it.url).isSuccess })

            transports.forEach { transport ->
                scope.launch { transport.subscribe(setOf(7101)).collect { gateway.accept(transport.url, it) } }
            }
            await { handled.get() == 1 }
            assertEquals(1, firstRelay.published.size)
            assertEquals(1, secondRelay.published.size)

            firstRelay.disconnectSubscribers()
            secondRelay.disconnectSubscribers()
            await { firstRelay.requests >= 2 && secondRelay.requests >= 2 }
            val second = NostrEvent.sign(BigInteger.ONE, 101, 7101, listOf(listOf("trace", traceId)), "second")
            assertTrue(gateway.publish(second).values.count { it.isSuccess } == 2)
            await { handled.get() == 2 }

            val flow = assertNotNull(traceStore.load(traceId))
            assertTrue(flow.messages.values.flatten().any { it.status == "publish_failed" })
            assertEquals(2, flow.messages.keys.count { it.messageType == "NostrEvent:7101" })
        } finally {
            scope.cancel()
            (transports + offline).forEach { it.close() }
            firstRelay.close()
            secondRelay.close()
        }
    }

    @Test
    fun `published quorum becomes unusable after Monero inclusion reorg`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            val run = harness.publishPayment(0, "97".repeat(32))
            assertNotNull(harness.collectPayment(run))
            harness.daemon.headers[1990] = p2pgate.monero.verifier.DaemonBlockHeader(1990, "00".repeat(32))
            run.pipelines.forEach { it.checkReorgs() }
            assertNull(harness.collectPayment(run))
            assertTrue(harness.env.indexer.deals.containsKey(harness.currentDeal().id))
            val flow = assertNotNull(harness.traceStore.load(harness.traceId))
            assertEquals(setOf("commit"), flow.messages.keys.filter { it.messageType == "ErgoTransaction" }.map { it.protocolObjectId }.toSet())
        }
    }

    @Test
    fun `source reorg after report blocks dependent destination settlement`() = runBlocking {
        RosenEndToEndHarness().use { harness ->
            harness.start()
            harness.commit()
            val sourceRun = harness.publishPayment(0, "98".repeat(32))
            val sourceQuorum = assertNotNull(harness.collectPayment(sourceRun))
            val sourceTransaction = harness.env.withRealBoxIds(RosenTransactionFactory.sourceReport(
                harness.env.indexer, harness.currentDeal(), harness.env.feeInput(), sourceRun.stamps.first().eventDigest.hexToBytes(),
                1000, sourceQuorum, "sourceReport", 1001, harness.traceSink,
            ))
            assertTrue(harness.env.verifyAction(harness.env.sourceTree(), 2, sourceTransaction, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
            assertTrue(harness.env.indexer.apply(sourceTransaction))
            val destinationRun = harness.publishPayment(1, "99".repeat(32))
            assertNotNull(harness.collectPayment(destinationRun, sourceRun))

            harness.daemon.headers[1990] = p2pgate.monero.verifier.DaemonBlockHeader(1990, "00".repeat(32))
            sourceRun.pipelines.forEach { it.checkReorgs() }
            assertNull(harness.collectPayment(destinationRun, sourceRun))
            assertEquals(1L, harness.currentDeal().longs(7)[3])
            val flow = assertNotNull(harness.traceStore.load(harness.traceId))
            assertEquals(setOf("commit", "sourceReport"), flow.messages.keys.filter { it.messageType == "ErgoTransaction" }.map { it.protocolObjectId }.toSet())
        }
    }

    private suspend fun await(predicate: () -> Boolean) = withTimeout(15_000) {
        while (!predicate()) delay(25)
    }
}
