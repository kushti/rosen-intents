package p2pgate.rosen.offchain

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.monero.verifier.PostgresRosenWatchStore
import p2pgate.monero.verifier.RosenWatchConflict
import p2pgate.monero.verifier.RosenWatchEntry
import p2pgate.monero.verifier.RosenWatchStatus
import p2pgate.rosen.trace.PostgresTraceStore

class PostgresStoresSpec {
    private lateinit var postgres: EmbeddedPostgres
    private lateinit var jdbcUrl: String

    @BeforeTest
    fun startDatabase() {
        postgres = EmbeddedPostgres.builder().start()
        jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
    }

    @AfterTest
    fun stopDatabase() {
        postgres.close()
    }

    @Test
    fun `reservations survive restart expiry confirmation and concurrent operators`() {
        val vault = ByteArray(32) { 1 }
        val deal = ByteArray(32) { 2 }
        val otherDeal = ByteArray(32) { 3 }
        PostgresSafetyStore(jdbcUrl).use { store ->
            assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(vault, 0, deal, 100, 10))
            assertEquals(ReservationResult.ALREADY_RESERVED, store.reserveNonce(vault, 0, deal, 100, 11))
            assertEquals(ReservationResult.CONFLICT, store.reserveNonce(vault, 0, otherDeal, 100, 11))
            assertEquals(ReservationResult.EXPIRED, store.reserveNonce(vault, 1, deal, 10, 10))
            assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(vault, 2, deal, 10, 0))
            assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(vault, 2, otherDeal, 20, 11))
            assertEquals(ReservationResult.ACCEPTED, store.reserveTxid("AB".repeat(32), deal, 100, 10))
            assertEquals(ReservationResult.ALREADY_RESERVED, store.reserveTxid("ab".repeat(32), deal, 100, 11))
            store.confirmNonce(vault, 0, deal)
            assertFailsWith<IllegalStateException> { store.confirmNonce(vault, 0, otherDeal) }
        }
        PostgresSafetyStore(jdbcUrl).use { store ->
            assertEquals(ReservationResult.CONFLICT, store.reserveNonce(vault, 0, otherDeal, 200, 150))
            txidSetRules(store)
        }

        val operators = 8
        val executor = Executors.newFixedThreadPool(operators)
        try {
            val ready = CountDownLatch(operators)
            val start = CountDownLatch(1)
            val futures = (0 until operators).map { index ->
                executor.submit<ReservationResult> {
                    PostgresSafetyStore(jdbcUrl).use { store ->
                        ready.countDown()
                        start.await()
                        store.reserveNonce(ByteArray(32) { 9 }, 7, ByteArray(32) { (index + 10).toByte() }, 1000, 10)
                    }
                }
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS))
            start.countDown()
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == ReservationResult.ACCEPTED })
            assertEquals(operators - 1, results.count { it == ReservationResult.CONFLICT })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `Monero watches execute real upserts lookups and restart recovery`() {
        val entry = RosenWatchEntry(
            dealId = "01".repeat(32), encodedTerms = byteArrayOf(1, 2, 3), address = "test-address", reportKind = 0,
            amountPiconero = 1_000_000_000_000uL, expiresAt = 2000, minConfirmations = 10,
        )
        PostgresRosenWatchStore(jdbcUrl).use { store ->
            store.register(entry)
            store.register(entry)
            assertFailsWith<RosenWatchConflict> { store.register(entry.copy(reportKind = 1)) }
            assertNull(store.dealForTxid("02".repeat(32)))
            store.update(
                entry.copy(
                    status = RosenWatchStatus.SIGNED, txid = "02".repeat(32), proof = "proof", inclusionHeight = 100,
                    inclusionBlockHash = "03".repeat(32), eventDigest = "04".repeat(32),
                ),
            )
            assertEquals(entry.dealId, store.dealForTxid("02".repeat(32)))
            assertEquals(1, store.byStatus(RosenWatchStatus.SIGNED).size)
            assertTrue(store.byStatus(RosenWatchStatus.WATCHING).isEmpty())
        }
        PostgresRosenWatchStore(jdbcUrl).use { store ->
            val restored = assertNotNull(store.find(entry.dealId))
            assertTrue(restored.sameRegistration(entry))
            assertEquals(RosenWatchStatus.SIGNED, restored.status)
            assertEquals(100L, restored.inclusionHeight)
            assertEquals("04".repeat(32), restored.eventDigest)
        }
    }

    @Test
    fun `trace messages and observations survive reload in timeline order`() {
        val later = traceRecord("trace-b", "message-b", 20, "received")
        val earlier = traceRecord("trace-b", "message-a", 10, "sent")
        val other = traceRecord("trace-a", "message-c", 15, "signed")
        PostgresTraceStore(jdbcUrl).use { store ->
            store.record(later)
            store.record(earlier)
            store.record(other)
            assertEquals(listOf("trace-a", "trace-b"), store.traceIds())
        }
        PostgresTraceStore(jdbcUrl).use { store ->
            val flow = assertNotNull(store.load("trace-b"))
            assertEquals(listOf("message-a", "message-b"), flow.messages.keys.map { it.messageId })
            assertEquals(listOf(10L, 20L), flow.messages.values.flatten().map { it.recordedAt })
            assertEquals("message-a", flow.messages.keys.first().requestId)
            assertNull(store.load("missing"))
        }
    }

    private fun traceRecord(traceId: String, messageId: String, recordedAt: Long, status: String): TraceRecord {
        val message = TraceMessage(
            messageId = messageId, traceId = traceId, deploymentId = "05".repeat(32), requestId = messageId,
            messageType = "PaymentStampRequest", sourceActor = "operator", destinationActor = "relay",
            transport = TraceTransport.WORKER, payloadHash = "06".repeat(32), sentAt = recordedAt,
        )
        val observation = TraceObservation(
            observationId = "observation-$messageId", messageId = messageId, traceId = traceId,
            phase = TracePhase.COMPLETE, actor = "operator", transport = TraceTransport.WORKER,
            status = status, recordedAt = recordedAt,
        )
        return TraceRecord(message, observation)
    }
}
