package p2pgate.rosen.offchain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SafetyStoreTest {
    @Test
    fun `nonce reservation is idempotent and rejects conflicting quorums`() {
        val store = InMemorySafetyStore()
        val vault = ByteArray(32) { 1 }
        val first = ByteArray(32) { 2 }
        val second = ByteArray(32) { 3 }
        assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(vault, 7, first, 120, 100))
        assertEquals(ReservationResult.ALREADY_RESERVED, store.reserveNonce(vault, 7, first, 120, 101))
        assertEquals(ReservationResult.CONFLICT, store.reserveNonce(vault, 7, second, 120, 101))
        assertEquals(ReservationResult.EXPIRED, store.reserveNonce(vault, 8, first, 100, 100))
        store.confirmNonce(vault, 7, first)
        assertEquals(ReservationResult.CONFLICT, store.reserveNonce(vault, 7, second, 130, 121))
        assertFailsWith<IllegalStateException> { store.confirmNonce(vault, 7, second) }
    }

    @Test
    fun `expired reservation can be replaced but txid cannot be reused before expiry`() {
        val store = InMemorySafetyStore()
        val first = ByteArray(32) { 2 }
        val second = ByteArray(32) { 3 }
        assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(ByteArray(32), 0, first, 110, 100))
        assertEquals(ReservationResult.ACCEPTED, store.reserveNonce(ByteArray(32), 0, second, 120, 111))
        assertEquals(ReservationResult.ACCEPTED, store.reserveTxid("ab".repeat(32), first, 110, 100))
        assertEquals(ReservationResult.CONFLICT, store.reserveTxid("ab".repeat(32), second, 120, 109))
        assertEquals(ReservationResult.ACCEPTED, store.reserveTxid("ab".repeat(32), second, 120, 110))
    }

    @Test
    fun `a payment set reserves all of its txids or none`() {
        txidSetRules(InMemorySafetyStore())
    }

    @Test
    fun `report height and board conflicts are explicit`() {
        assert(ReportHeightPolicy.acceptable(1000, 1002, 900))
        assert(!ReportHeightPolicy.acceptable(1000, 1003, 900))
        assert(ReportHeightPolicy.acceptableForContract(1000, 1030, 900))
        assert(!ReportHeightPolicy.acceptableForContract(1000, 1031, 900))
        val index = BoardConflictIndex()
        assertNull(index.preDeal(ByteArray(32), 1, ByteArray(32) { 1 }))
        assertNull(index.preDeal(ByteArray(32), 1, ByteArray(32) { 1 }))
        assertEquals("02".repeat(32), index.preDeal(ByteArray(32), 1, ByteArray(32) { 2 })?.conflictingId)
    }
}

/** Shared by the in-memory and the PostgreSQL store. */
internal fun txidSetRules(store: SafetyStore) {
    val first = ByteArray(32) { 2 }
    val second = ByteArray(32) { 3 }
    val a = "a1".repeat(32)
    val b = "b2".repeat(32)
    val c = "c3".repeat(32)
    assertEquals(ReservationResult.ACCEPTED, store.reserveTxid(b, first, 200, 100))
    // One txid of the set belongs to another deal: nothing is reserved, so the free one stays free.
    assertEquals(ReservationResult.CONFLICT, store.reserveTxids(listOf(a, b), second, 200, 100))
    assertEquals(ReservationResult.ACCEPTED, store.reserveTxid(a, first, 200, 100))
    assertEquals(ReservationResult.ALREADY_RESERVED, store.reserveTxids(listOf(b.uppercase(), a), first, 200, 101))
    assertEquals(ReservationResult.ACCEPTED, store.reserveTxids(listOf(a, b, c), first, 200, 101))
    assertEquals(ReservationResult.CONFLICT, store.reserveTxid(c, second, 200, 102))
    assertEquals(ReservationResult.EXPIRED, store.reserveTxids(listOf("d4".repeat(32), "e5".repeat(32)), second, 100, 100))
    assertFailsWith<IllegalArgumentException> { store.reserveTxids(listOf(a, a), first, 200, 101) }
    assertFailsWith<IllegalArgumentException> { store.reserveTxids(emptyList(), first, 200, 101) }
}
