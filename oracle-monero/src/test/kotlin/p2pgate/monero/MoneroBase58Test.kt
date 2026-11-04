package p2pgate.monero

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Spec §8.1: block-wise base58, every block size, canonical padding. */
class MoneroBase58Test {

    @Test
    fun `block sizes 1 to 8 encode to the table sizes and round-trip`() {
        val expectedChars = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
        for (size in 1..8) {
            val block = ByteArray(size) { (0x40 + it).toByte() }
            val encoded = MoneroBase58.encode(block)
            assertEquals(expectedChars[size], encoded.length, "block size $size")
            assertContentEquals(block, MoneroBase58.decode(encoded), "block size $size")
        }
    }

    @Test
    fun `maximum value for each block size round-trips`() {
        for (size in 1..8) {
            val block = ByteArray(size) { 0xff.toByte() }
            assertContentEquals(block, MoneroBase58.decode(MoneroBase58.encode(block)), "block size $size")
        }
    }

    @Test
    fun `leading zero bytes round-trip as leading ones`() {
        val data = byteArrayOf(0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8)
        val encoded = MoneroBase58.encode(data)
        assertEquals("111", encoded.substring(0, 3))
        assertContentEquals(data, MoneroBase58.decode(encoded))
    }

    @Test
    fun `all-zero blocks encode as all ones`() {
        assertEquals("11", MoneroBase58.encode(byteArrayOf(0)))
        assertEquals("11111111111", MoneroBase58.encode(ByteArray(8)))
        assertContentEquals(ByteArray(9), MoneroBase58.decode("11111111111" + "11"))
    }

    @Test
    fun `non-canonical padding rejected`() {
        // For each partial block size, the smallest value that does not fit in
        // that many bytes must be rejected: it only encodes canonically in the
        // next block size up.
        val table = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
        for (size in 1..7) {
            val s = numToBase58(1uL shl (8 * size), table[size])
            assertFailsWith<IllegalArgumentException>("size $size: $s") { MoneroBase58.decode(s) }
        }
        // 2 chars -> 1 byte; "zz" = 3363 > 255.
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("zz") }
    }

    @Test
    fun `block overflow rejected`() {
        // 11 'z' chars = 58^11 - 1, above 2^64 - 1.
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("zzzzzzzzzzz") }
    }

    private fun numToBase58(v: ULong, chars: Int): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        val out = CharArray(chars)
        var num = v
        for (i in chars - 1 downTo 0) {
            out[i] = alphabet[(num % 58uL).toInt()]
            num /= 58uL
        }
        return String(out)
    }

    @Test
    fun `invalid alphabet character rejected`() {
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("0OIl") }
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode(" ") }
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("121\n") }
    }

    @Test
    fun `invalid block length rejected`() {
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("1") }
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("1111") }
        assertFailsWith<IllegalArgumentException> { MoneroBase58.decode("11111111") }
    }

    @Test
    fun `empty input decodes to empty`() {
        assertContentEquals(ByteArray(0), MoneroBase58.decode(""))
    }
}
