package p2pgate.monero

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Spec §8.2: address decoding against every vector plus hardcoded negatives. */
class MoneroAddressTest {

    @Test
    fun `every address vector decodes and round-trips`() {
        for (vector in TestVectors.section("addresses")) {
            val name = vector.str("name")
            val info = MoneroAddress.decodeAddress(vector.str("address"))
            assertEquals(vector.str("network"), info.network.name.lowercase(), name)
            assertEquals(vector.str("kind"), info.kind.name.lowercase(), name)
            assertEquals(vector.str("bytes"), info.bytes.toHex(), name)
            assertEquals(vector.str("address"), MoneroAddress.encodeAddress(info), "$name round-trip")
        }
    }

    @Test
    fun `decoded bytes include the prefix and the checksum`() {
        val vector = TestVectors.byName("addresses", "mainnet-standard-1")
        val info = MoneroAddress.decodeAddress(vector.str("address"))
        assertEquals(MoneroAddress.STANDARD_SIZE, info.bytes.size)
        assertEquals(18, info.bytes[0].toInt() and 0xff)
    }

    @Test
    fun `truncated address rejected`() {
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress("42ey") }
    }

    @Test
    fun `empty string rejected`() {
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress("") }
    }

    @Test
    fun `invalid character rejected`() {
        // '0' is not in the base58 alphabet.
        val vector = TestVectors.byName("addresses", "mainnet-standard-1")
        val invalid = vector.str("address").dropLast(1) + "0"
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress(invalid) }
    }

    @Test
    fun `whitespace rejected`() {
        val vector = TestVectors.byName("addresses", "mainnet-standard-1")
        val address = vector.str("address")
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress(" $address") }
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress("$address\n") }
    }

    @Test
    fun `checksum-mutated address rejected`() {
        val vector = TestVectors.byName("addresses", "mainnet-standard-1")
        val address = vector.str("address")
        val mutatedLast = if (address.last() == 'm') 'n' else 'm'
        val mutated = address.dropLast(1) + mutatedLast
        assertFailsWith<IllegalArgumentException> { MoneroAddress.decodeAddress(mutated) }
    }

    @Test
    fun `integrated addresses decode but the hash functions reject them`() {
        for (vector in TestVectors.section("addresses")) {
            if (vector.str("kind") != "integrated") continue
            val info = MoneroAddress.decodeAddress(vector.str("address"))
            assertEquals(AddressKind.INTEGRATED, info.kind, vector.str("name"))
            assertEquals(MoneroAddress.INTEGRATED_SIZE, info.bytes.size, vector.str("name"))
            assertFailsWith<IllegalArgumentException> { Hashes.addressHash(info, ByteArray(32)) }
            assertFailsWith<IllegalArgumentException> { Hashes.recipientHash(info, ByteArray(16), 1uL) }
        }
    }
}
