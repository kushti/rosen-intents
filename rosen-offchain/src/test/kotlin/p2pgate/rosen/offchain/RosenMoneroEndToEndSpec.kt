package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import p2pgate.dealprotocol.Blake2b256
import p2pgate.monero.MoneroAddress
import p2pgate.monero.verifier.DaemonBlockHeader
import p2pgate.monero.verifier.DaemonTx
import p2pgate.monero.verifier.RosenMoneroPipeline
import p2pgate.rosen.offchain.nostr.KtorRelayTransport
import p2pgate.rosen.offchain.nostr.LocalNostrRelay
import p2pgate.rosen.offchain.nostr.StampEvents
import p2pgate.rosen.trace.InMemoryTraceStore
import p2pgate.rosen.trace.TraceHtml
import p2pgate.rosen.trace.exportJsonl

class RosenMoneroEndToEndSpec {
    @Test
    fun `real Monero pipeline relay operators contracts and tracing work together`() = runBlocking {
        val env = RosenFactoryContractSpec().FactoryEnvironment()
        val address = MoneroAddress.decodeAddress(TEST_MONERO_ADDRESS)
        val vault = env.vaultIdBytes()
        val sourcePool = env.sourcePoolIdBytes()
        val destinationPool = env.destinationPoolIdBytes()
        val amount = 1_000_000_000_000L
        val commitment = RosenMonero.addressCommitment(address, RosenMonero.AddressField.SERVICE_DEPOSIT, vault, 0, amount)
        val receivingCommitment = RosenMonero.addressCommitment(address, RosenMonero.AddressField.RECEIVING, vault, 0, amount)
        val terms = RosenDealTerms(
            vault, 0, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 }, commitment, ByteArray(32) { 7 },
            amount, 2, ByteArray(32) { 22 }, receivingCommitment, amount, 100,
            sourcePool, destinationPool, 10_000, 2_000_000,
        )
        val deal = env.withDealId(env.deal(status = 0), terms.dealId)
        env.indexer.deals[deal.id] = TrackedDeal(deal)
        val daemon = FakeDaemonRpc()
        val wallet = FakeWalletRpc()
        val txid = "9e".repeat(32)
        daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
        daemon.headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32))
        val relay = LocalNostrRelay()
        val traceStore = InMemoryTraceStore()
        val traceSink = TraceSink { traceStore.record(it) }
        val scope = CoroutineScope(Dispatchers.IO)
        try {
            val transport = KtorRelayTransport(relay.url, authSecret = BigInteger.ONE)
            val received = java.util.Collections.synchronizedList(mutableListOf<p2pgate.rosen.offchain.nostr.NostrEvent>())
            val sourceEventIds = mutableListOf<String>()
            val destinationEventIds = mutableListOf<String>()
            val gateway = p2pgate.rosen.offchain.nostr.NostrGateway(listOf(transport), traceSink = traceSink, actor = "relay-gateway") { _, event -> received += event }
            val stamps = (0 until 5).map { index ->
                val signer = PaymentOperator(env.indexer, InMemorySafetyStore(), sourcePool, index, env.operatorBigInteger(index), traceSink)
                val log = RecordingEventLog()
                val pipeline = RosenMoneroPipeline(env.indexer, p2pgate.monero.verifier.InMemoryRosenWatchStore(), daemon, wallet, signer, p2pgate.monero.Network.MAINNET, 10, log, AllOutputsPaid)
                val registered = pipeline.register(terms.encode(), TEST_MONERO_ADDRESS, 0, 1_900_000_000, null, 1_800_000_000)
                assertTrue(registered is RosenMoneroPipeline.RegisterResult.Registered)
                val outcome = pipeline.attest(terms.dealId.toHex(), txid, "proof-for-tests", 1000, 1000, 1_800_000_000)
                val accepted = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(outcome)
                val stamp = accepted.stamp
                val event = StampEvents.payment(env.operatorBigInteger(index), 100, stamp, Blake2b256.digest(terms.dealId).toHex())
                val results = gateway.publish(event)
                assertTrue(results.values.all { it.isSuccess })
                sourceEventIds += event.id
                stamp
            }
            scope.launch {
                transport.subscribe(setOf(7101)).collect { gateway.accept(relay.url, it) }
            }
            withTimeout(5000) { while (received.size < 5) delay(25) }
            assertEquals(5, relay.published.size)
            val quorum = StampEvents.collectPayment(
                received, env.indexer.manifest.deploymentId, sourcePool, terms.dealId, 0,
                stamps.first().eventDigest.hexToBytes(), 1000,
                (0 until 8).map(env::operatorBigInteger).map(RosenSchnorr::publicKey),
            )
            assertNotNull(quorum)
            val sourceTransaction = RosenTransactionFactory.sourceReport(env.indexer, deal, env.feeInput(), stamps.first().eventDigest.hexToBytes(), 1000, quorum, "sourceReport", 1000, traceSink)
            assertTrue(env.verifyAction(env.sourceTree(), 2, sourceTransaction, longVars = setOf(3), byteVars = setOf(0, 1, 6)))
            assertTrue(env.indexer.apply(sourceTransaction))

            val destinationTxid = "8e".repeat(32)
            daemon.txs[destinationTxid] = DaemonTx(destinationTxid, 1990, false, 0uL, listOf(destinationTxid))
            val destinationStamps = (0 until 5).map { index ->
                val signer = PaymentOperator(env.indexer, InMemorySafetyStore(), destinationPool, index, env.operatorBigInteger(index), traceSink)
                val pipeline = RosenMoneroPipeline(env.indexer, p2pgate.monero.verifier.InMemoryRosenWatchStore(), daemon, wallet, signer, p2pgate.monero.Network.MAINNET, 10, RecordingEventLog(), AllOutputsPaid)
                val registered = pipeline.register(terms.encode(), TEST_MONERO_ADDRESS, 1, 1_900_000_000, null, 1_800_000_000)
                assertTrue(registered is RosenMoneroPipeline.RegisterResult.Registered)
                val outcome = pipeline.attest(terms.dealId.toHex(), destinationTxid, "destination-proof-for-tests", 1000, 1000, 1_800_000_000)
                val accepted = assertIs<RosenMoneroPipeline.AttestOutcome.Accepted>(outcome)
                val stamp = accepted.stamp
                val event = StampEvents.payment(env.operatorBigInteger(index), 100, stamp, Blake2b256.digest(terms.dealId).toHex())
                assertTrue(gateway.publish(event).values.all { it.isSuccess })
                destinationEventIds += event.id
                stamp
            }
            withTimeout(5000) { while (received.size < 10) delay(25) }
            assertEquals(10, relay.published.size)
            val destinationQuorum = StampEvents.collectPayment(
                received, env.indexer.manifest.deploymentId, destinationPool, terms.dealId, 1,
                destinationStamps.first().eventDigest.hexToBytes(), 1000,
                (0 until 8).map(env::operatorBigInteger).map(RosenSchnorr::publicKey),
            )
            assertNotNull(destinationQuorum)
            val mergeTransaction = RosenTransactionFactory.serviceMerge(
                env.indexer, sourceTransaction.outputs[0], env.feeInput(), destinationStamps.first().eventDigest.hexToBytes(),
                1000, destinationQuorum, "serviceMerge", 1001, traceSink,
            )
            assertTrue(env.verifyServiceMerge(mergeTransaction))
            assertTrue(env.indexer.apply(mergeTransaction))
            assertTrue(env.indexer.deals.isEmpty())

            val traceId = Blake2b256.digest(terms.dealId).toHex()
            withTimeout(5000) {
                while (traceStore.load(traceId)?.messages?.entries?.count { (message, observations) ->
                        message.messageType == "NostrEvent:7101" && observations.any { it.phase == TracePhase.COMPLETE }
                    } != 10
                ) delay(25)
            }
            val flow = assertNotNull(traceStore.load(traceId))
            val nostrMessages = flow.messages.filterKeys { it.messageType == "NostrEvent:7101" }
            assertEquals((sourceEventIds + destinationEventIds).toSet(), nostrMessages.keys.map { it.messageId }.toSet())
            (sourceEventIds + destinationEventIds).forEach { eventId ->
                val entry = assertNotNull(nostrMessages.entries.singleOrNull { it.key.messageId == eventId })
                assertEquals(
                    setOf(TracePhase.SEND, TracePhase.RECEIVE, TracePhase.VALIDATION, TracePhase.PROCESSING, TracePhase.COMPLETE),
                    entry.value.map { it.phase }.toSet(),
                )
                assertEquals("completed", entry.value.single { it.phase == TracePhase.COMPLETE }.status)
            }
            val workerMessages = flow.messages.filterKeys { it.messageType == "PaymentStampRequest" }
            assertEquals(10, workerMessages.size)
            assertEquals(5, workerMessages.keys.count { it.sourceActor.startsWith(sourcePool.toHex()) })
            assertEquals(5, workerMessages.keys.count { it.sourceActor.startsWith(destinationPool.toHex()) })
            assertTrue(workerMessages.values.all { observations -> observations.single().let { it.phase == TracePhase.COMPLETE && it.status == "signed" } })
            val chainMessages = flow.messages.filterKeys { it.messageType == "ErgoTransaction" }
            assertEquals(setOf("sourceReport", "serviceMerge"), chainMessages.keys.map { it.protocolObjectId }.toSet())
            assertTrue(chainMessages.values.all { observations -> observations.single().let { it.phase == TracePhase.SEND && it.status == "broadcast" } })
            val html = TraceHtml.flow(flow)
            assertTrue(html.contains("NostrEvent:7101") && html.contains("ErgoTransaction"))
            assertTrue(html.contains("sourceReport") && html.contains("serviceMerge"))
            assertTrue(html.contains("Actor sequence") && html.contains("Delivery and processing timeline"))
            val export = flow.exportJsonl()
            assertTrue((sourceEventIds + destinationEventIds).all(export::contains))
        } finally {
            scope.cancel()
            relay.close()
        }
    }
}
