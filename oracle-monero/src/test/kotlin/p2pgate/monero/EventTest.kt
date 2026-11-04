package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/** Spec §8.4 (event half): 142-byte layout, eventId vectors, mutation, u64 boundary. */
class EventTest {

    @Test
    fun `every event vector matches`() {
        for (vector in TestVectors.section("events")) {
            val name = vector.str("name")
            val info = MoneroAddress.decodeAddress(vector.str("address"))
            val invoiceId = hexToBytes(vector.str("invoice"))
            val bytes = Event.eventBytes(
                address = info,
                version = vector.str("version").toInt(),
                eventType = vector.str("eventType").toInt(),
                invoiceId = invoiceId,
                txid = hexToBytes(vector.str("txid")),
                amountPiconero = vector.str("amount").toULong(),
                blockHeight = vector.str("height").toULong(),
            )
            assertEquals(Event.EVENT_SIZE, bytes.size, name)
            assertEquals(vector.str("bytes"), bytes.toHex(), name)
            assertEquals(vector.str("id"), Event.eventId(bytes).toHex(), name)
            assertEquals(vector.str("addressHash"), Hashes.addressHash(info, invoiceId).toHex(), name)
        }
    }

    @Test
    fun `one-bit mutation in each field changes the event id`() {
        val vector = TestVectors.byName("events", "event-mainnet-standard")
        val bytes = hexToBytes(vector.str("bytes"))
        val id = vector.str("id")
        val fieldOffsets = listOf(
            Event.VERSION_OFFSET,
            Event.EVENT_TYPE_OFFSET,
            Event.NETWORK_OFFSET,
            Event.ADDRESS_HASH_OFFSET,
            Event.INVOICE_OFFSET,
            Event.TXID_OFFSET,
            Event.AMOUNT_OFFSET,
            Event.HEIGHT_OFFSET,
        )
        for (offset in fieldOffsets) {
            val mutated = bytes.copyOf()
            mutated[offset] = (mutated[offset].toInt() xor 1).toByte()
            assertNotEquals(id, Blake2b256.digest(mutated).toHex(), "offset $offset")
        }
    }

    @Test
    fun `u64 boundary amount above Long MAX encodes unsigned`() {
        val vector = TestVectors.byName("events", "event-u64-boundary")
        assertEquals("9223372036854775808", vector.str("amount"))
        val bytes = hexToBytes(vector.str("bytes"))
        assertEquals("8000000000000000", bytes.copyOfRange(Event.AMOUNT_OFFSET, Event.AMOUNT_OFFSET + 8).toHex())

        val info = MoneroAddress.decodeAddress(vector.str("address"))
        val built = Event.eventBytes(
            address = info,
            version = 1,
            eventType = 1,
            invoiceId = hexToBytes(vector.str("invoice")),
            txid = hexToBytes(vector.str("txid")),
            amountPiconero = 1uL shl 63,
            blockHeight = vector.str("height").toULong(),
        )
        assertContentEquals(bytes, built)
        assertEquals(vector.str("id"), Event.eventId(built).toHex())
    }

    @Test
    fun `zero amount rejected`() {
        val vector = TestVectors.byName("events", "event-mainnet-standard")
        val info = MoneroAddress.decodeAddress(vector.str("address"))
        assertFailsWith<IllegalArgumentException> {
            Event.eventBytes(
                address = info,
                version = 1,
                eventType = 1,
                invoiceId = hexToBytes(vector.str("invoice")),
                txid = hexToBytes(vector.str("txid")),
                amountPiconero = 0uL,
                blockHeight = 1uL,
            )
        }
    }

    @Test
    fun `network byte is derived from the address`() {
        val expected = mapOf(
            "event-mainnet-standard" to 0,
            "event-stagenet-subaddress" to 1,
            "event-testnet-standard" to 2,
        )
        for ((name, code) in expected) {
            val bytes = hexToBytes(TestVectors.byName("events", name).str("bytes"))
            assertEquals(code, bytes[Event.NETWORK_OFFSET].toInt() and 0xff, name)
        }
    }
}
