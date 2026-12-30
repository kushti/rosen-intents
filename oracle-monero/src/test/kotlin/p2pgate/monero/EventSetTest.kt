package p2pgate.monero

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Digest of a deal paid by several Monero transactions (`Event.eventSetBytes`). */
class EventSetTest {
    private val addressHash = ByteArray(32) { 0x11 }
    private val dealId = ByteArray(32) { 0x22 }
    private val low = Event.SetPayment(ByteArray(32) { 0x33 }, 3_000_001uL)
    private val high = Event.SetPayment(ByteArray(32) { 0xaa.toByte() }, 3_000_005uL)

    private fun bytes(payments: List<Event.SetPayment>, amount: ULong = 500_000_000_000uL, network: Int = 2) =
        Event.eventSetBytes(network, addressHash, dealId, amount, payments)

    @Test
    fun `fixed vector matches`() {
        val encoded = bytes(listOf(low, high))
        assertEquals(185, encoded.size)
        assertEquals("49835a8c09803bc8971bfb2f3a7f15cc3522e62532f1704ac913d39d00da9609", Event.eventSetId(encoded).toHex())
    }

    @Test
    fun `python vectors match`() {
        val vectors = TestVectors.section("eventSets")
        assertEquals(listOf(2, 3, 4), vectors.map { it.getValue("payments").jsonArray.size })
        for (vector in vectors) {
            val payments = vector.getValue("payments").jsonArray.map { it.jsonObject }
                .map { Event.SetPayment(hexToBytes(it.str("txid")), it.str("height").toULong()) }
            val encoded = Event.eventSetBytes(
                MoneroAddress.decodeAddress(vector.str("address")), hexToBytes(vector.str("invoice")), vector.str("amount").toULong(), payments,
            )
            assertEquals(vector.str("bytes"), encoded.toHex(), vector.str("name"))
            assertEquals(vector.str("id"), Event.eventSetId(encoded).toHex(), vector.str("name"))
        }
    }

    @Test
    fun `request order does not change the digest`() {
        assertContentEquals(bytes(listOf(low, high)), bytes(listOf(high, low)))
    }

    @Test
    fun `txids sort as unsigned bytes`() {
        // 0xaa is negative as a signed byte; it must still sort after 0x33.
        val encoded = bytes(listOf(high, low))
        assertEquals(0x33, encoded[Event.EVENT_SET_HEADER_SIZE].toInt() and 0xff)
        assertEquals(0xaa, encoded[Event.EVENT_SET_HEADER_SIZE + Event.EVENT_SET_ITEM_SIZE].toInt() and 0xff)
    }

    @Test
    fun `every field changes the digest`() {
        val base = Event.eventSetId(bytes(listOf(low, high))).toHex()
        assertNotEquals(base, Event.eventSetId(bytes(listOf(low, high), amount = 500_000_000_001uL)).toHex())
        assertNotEquals(base, Event.eventSetId(bytes(listOf(low, high), network = 1)).toHex())
        assertNotEquals(base, Event.eventSetId(bytes(listOf(low, Event.SetPayment(high.txid, 3_000_006uL)))).toHex())
        assertNotEquals(base, Event.eventSetId(bytes(listOf(low, high, Event.SetPayment(ByteArray(32) { 0x44 }, 3_000_002uL)))).toHex())
        assertNotEquals(base, Event.eventSetId(Event.eventSetBytes(2, addressHash, ByteArray(32) { 0x23 }, 500_000_000_000uL, listOf(low, high))).toHex())
    }

    @Test
    fun `sizes outside two to four payments and duplicates are refused`() {
        assertFailsWith<IllegalArgumentException> { bytes(listOf(low)) }
        assertFailsWith<IllegalArgumentException> { bytes(emptyList()) }
        assertFailsWith<IllegalArgumentException> { bytes(List(5) { Event.SetPayment(ByteArray(32) { _ -> (it + 1).toByte() }, 1uL) }) }
        assertFailsWith<IllegalArgumentException> { bytes(listOf(low, Event.SetPayment(low.txid.copyOf(), 7uL))) }
        assertEquals(4, bytes(List(4) { Event.SetPayment(ByteArray(32) { _ -> (it + 1).toByte() }, 1uL) })[Event.EVENT_SET_DOMAIN.size].toInt())
    }

    @Test
    fun `the single event and the set never share a length`() {
        assertFailsWith<IllegalArgumentException> { Event.eventSetId(ByteArray(Event.EVENT_SIZE)) }
        assertFailsWith<IllegalArgumentException> { Event.eventId(bytes(listOf(low, high))) }
    }
}
