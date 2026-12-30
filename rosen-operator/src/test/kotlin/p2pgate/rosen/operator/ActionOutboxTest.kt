package p2pgate.rosen.operator

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox

class ActionOutboxTest {
    private val input = RosenBox("01".repeat(32), "pool", 1_000_000, 1, emptyList(), emptyMap())
    private val transaction = ChainTransaction("tx", 10, listOf(input), emptyList(), listOf(input.copy(id = "next")))

    @Test
    fun `outbox enforces approval state version input conflicts and exact retry`() {
        val store = InMemoryOperatorStore()
        val outbox = ActionOutbox(store, approvalExpirySeconds = 60, clockSeconds = { 100 })
        val prepared = outbox.prepare(OperatorActionType.OPEN_DISPUTE, transaction, 10, "open-1")
        assertEquals(OutboxState.PREPARED, prepared.state)
        assertFailsWith<IllegalArgumentException> { outbox.approve(prepared.id, prepared.requestHash, 11) }
        assertFailsWith<IllegalArgumentException> { outbox.prepare(OperatorActionType.OPEN_DISPUTE, transaction, 10, "other") }
        assertEquals(prepared.id, outbox.prepare(OperatorActionType.OPEN_DISPUTE, transaction, 10, "open-1").id)

        outbox.approve(prepared.id, prepared.requestHash, 10)
        outbox.markSigned(prepared.id, "signed", "json", "tx-id")
        outbox.markBroadcast(prepared.id, "tx-id")
        assertEquals("json", outbox.signedJsonForRetry(prepared.id))
        outbox.markConfirmed(prepared.id)
        assertEquals(OutboxState.CONFIRMED, store.findAction(prepared.id)?.state)
        assertFailsWith<IllegalArgumentException> { outbox.markBroadcast(prepared.id, "tx-id") }
    }

    @Test
    fun `a failed broadcast can be retried while its inputs are free`() {
        val store = InMemoryOperatorStore()
        val outbox = ActionOutbox(store, 60) { 100 }
        val action = outbox.prepare(OperatorActionType.VOTE, transaction, 10)
        outbox.approve(action.id, action.requestHash, 10)
        outbox.markSigned(action.id, "signed", "json", "vote-id")
        outbox.markBroadcast(action.id, "vote-id")
        outbox.markFailed(action.id, "lost")
        assertEquals("json", outbox.signedJsonForRetry(action.id))
        outbox.markFailed(action.id, "refused by the node")
        assertEquals("refused by the node", store.findAction(action.id)?.error)

        val other = outbox.prepare(OperatorActionType.OPEN_DISPUTE, transaction, 11)
        assertFailsWith<IllegalArgumentException> { outbox.signedJsonForRetry(action.id) }
        outbox.cancel(other.id, other.requestHash)
        outbox.markBroadcast(action.id, "vote-id")
        assertEquals(OutboxState.BROADCAST, store.findAction(action.id)?.state)
    }

    @Test
    fun `expiry cancellation and reorg are explicit`() {
        var now = 100L
        val store = InMemoryOperatorStore()
        val outbox = ActionOutbox(store, 60) { now }
        val action = outbox.prepare(OperatorActionType.VOTE, transaction, 10)
        now = 161
        assertFailsWith<IllegalArgumentException> { outbox.approve(action.id, action.requestHash, 10) }
        outbox.cancel(action.id, action.requestHash)
        assertEquals(OutboxState.CANCELLED, store.findAction(action.id)?.state)

        val broadcast = outbox.prepare(OperatorActionType.VOTE, transaction, 10)
        outbox.approve(broadcast.id, broadcast.requestHash, 10)
        outbox.markSigned(broadcast.id, "signed", "json", "vote-id")
        outbox.markBroadcast(broadcast.id, "vote-id")
        outbox.markReorged(broadcast.id)
        assertEquals(OutboxState.REORGED, store.findAction(broadcast.id)?.state)

        val signed = outbox.prepare(OperatorActionType.VOTE, transaction, 11)
        assertFailsWith<IllegalArgumentException> { outbox.markConfirmed(signed.id) }
        outbox.approve(signed.id, signed.requestHash, 11)
        assertFailsWith<IllegalArgumentException> { outbox.markConfirmed(signed.id) }
        outbox.markSigned(signed.id, "signed", "json", "signed-vote-id")
        outbox.markConfirmed(signed.id)
        assertEquals(OutboxState.CONFIRMED, store.findAction(signed.id)?.state)
        assertEquals(emptySet(), store.conflictingActiveInputs(setOf(input.id)))
        assertFailsWith<IllegalArgumentException> { outbox.markBroadcast(signed.id, "signed-vote-id") }
    }

    @Test
    fun `an action cancelled while it is being signed is not marked signed`() {
        val race = Race(pauseOn = OutboxState.CANCELLED, approved = true)
        val (cancelled, signed) = race.run({ race.cancel() }, { race.sign() })
        assertTrue(cancelled.isSuccess)
        assertTrue(signed.isFailure, "the executor would submit a cancelled action")
        assertEquals(OutboxState.CANCELLED, race.state())
    }

    @Test
    fun `an action that is being marked signed can no longer be cancelled`() {
        val race = Race(pauseOn = OutboxState.SIGNED, approved = true)
        val (signed, cancelled) = race.run({ race.sign() }, { race.cancel() })
        assertTrue(signed.isSuccess)
        assertTrue(cancelled.isFailure)
        assertEquals(OutboxState.SIGNED, race.state())
    }

    @Test
    fun `an approval does not undo a cancellation`() {
        val race = Race(pauseOn = OutboxState.APPROVED, approved = false)
        val (approved, cancelled) = race.run({ race.approve() }, { race.cancel() })
        assertTrue(approved.isSuccess)
        assertTrue(cancelled.isSuccess)
        assertEquals(OutboxState.CANCELLED, race.state())
        assertTrue(runCatching { race.sign() }.isFailure)
    }

    /** Holds the first call at its database write until the second call has finished or waits for a lock. */
    private inner class Race(private val pauseOn: OutboxState, approved: Boolean) {
        private val memory = InMemoryOperatorStore()
        private val writing = CountDownLatch(1)
        private val release = CountDownLatch(1)

        @Volatile
        private var armed = false
        private val outbox = ActionOutbox(
            object : OperatorStore by memory {
                override fun updateAction(action: ActionRecord) {
                    if (armed && action.state == pauseOn) {
                        writing.countDown()
                        check(release.await(10, TimeUnit.SECONDS))
                    }
                    memory.updateAction(action)
                }
            },
            60,
        ) { 100 }
        private val action = outbox.prepare(OperatorActionType.VOTE, transaction, 10)

        init {
            if (approved) approve()
            armed = true
        }

        fun approve() = outbox.approve(action.id, action.requestHash, 10)
        fun sign() = outbox.markSigned(action.id, "signed", "json", "vote-id")
        fun cancel() = outbox.cancel(action.id, action.requestHash)
        fun state() = memory.findAction(action.id)?.state

        fun run(first: () -> ActionRecord, second: () -> ActionRecord): Pair<Result<ActionRecord>, Result<ActionRecord>> {
            var firstResult: Result<ActionRecord>? = null
            var secondResult: Result<ActionRecord>? = null
            val firstThread = thread { firstResult = runCatching(first) }
            assertTrue(writing.await(10, TimeUnit.SECONDS))
            val secondThread = thread { secondResult = runCatching(second) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (secondThread.isAlive && secondThread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1)
            release.countDown()
            firstThread.join(10_000)
            secondThread.join(10_000)
            return checkNotNull(firstResult) to checkNotNull(secondResult)
        }
    }
}
