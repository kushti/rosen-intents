package p2pgate.monero

/**
 * Monero's block-wise base58 (`specs/monero-implementation.md` §2.1) — NOT
 * Bitcoin's whole-string base58. Encoding works on 8-byte big-endian blocks;
 * each full block becomes 11 characters and the final block of `n` bytes
 * becomes [ENCODED_BLOCK_SIZES]`[n]` characters. Leading zero bytes encode as
 * leading `1` characters; the decoder rejects non-canonical padding (via a
 * re-encode comparison) and block values that do not fit the block size.
 */
object MoneroBase58 {

    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private const val FULL_BLOCK_BYTES = 8
    private const val FULL_BLOCK_CHARS = 11

    /** Characters per decoded block size 0..8 (`encoded_block_sizes` in Monero's base58.cpp). */
    private val ENCODED_BLOCK_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)

    private val REVERSE = IntArray(128) { -1 }.also { table ->
        ALPHABET.forEachIndexed { index, c -> table[c.code] = index }
    }

    fun encode(data: ByteArray): String {
        val out = StringBuilder()
        var offset = 0
        while (offset < data.size) {
            val size = minOf(FULL_BLOCK_BYTES, data.size - offset)
            out.append(encodeBlock(data, offset, size))
            offset += size
        }
        return out.toString()
    }

    fun decode(s: String): ByteArray {
        for (c in s) {
            require(c.code < 128 && REVERSE[c.code] >= 0) { "invalid base58 character '$c'" }
        }
        var fullBlocks = s.length / FULL_BLOCK_CHARS
        var lastChars = s.length % FULL_BLOCK_CHARS
        if (lastChars == 0) {
            if (fullBlocks == 0) return ByteArray(0)
            fullBlocks -= 1
            lastChars = FULL_BLOCK_CHARS
        }
        val lastSize = decodedBlockSize(lastChars)
        val out = ByteArray(fullBlocks * FULL_BLOCK_BYTES + lastSize)
        var offset = 0
        for (i in 0 until fullBlocks) {
            decodeBlock(s, i * FULL_BLOCK_CHARS, FULL_BLOCK_CHARS, out, offset, FULL_BLOCK_BYTES)
            offset += FULL_BLOCK_BYTES
        }
        if (lastSize > 0) decodeBlock(s, fullBlocks * FULL_BLOCK_CHARS, lastChars, out, offset, lastSize)
        require(encode(out) == s) { "non-canonical base58 padding" }
        return out
    }

    private fun encodeBlock(data: ByteArray, offset: Int, size: Int): String {
        var num = 0uL
        for (i in 0 until size) num = (num shl 8) or (data[offset + i].toInt() and 0xff).toULong()
        val chars = ENCODED_BLOCK_SIZES[size]
        val out = CharArray(chars) { ALPHABET[0] }
        var i = chars - 1
        while (i >= 0) {
            out[i] = ALPHABET[(num % 58uL).toInt()]
            num /= 58uL
            i--
        }
        return String(out)
    }

    private fun decodeBlock(s: String, charOffset: Int, chars: Int, out: ByteArray, offset: Int, size: Int) {
        var num = 0uL
        for (i in 0 until chars) {
            val digit = REVERSE[s[charOffset + i].code].toULong()
            require(num <= (ULong.MAX_VALUE - digit) / 58uL) { "base58 block overflow" }
            num = num * 58uL + digit
        }
        if (size < FULL_BLOCK_BYTES) {
            require(num < (1uL shl (8 * size))) { "base58 block overflow" }
        }
        for (i in 0 until size) out[offset + size - 1 - i] = (num shr (8 * i)).toByte()
    }

    private fun decodedBlockSize(chars: Int): Int {
        for (size in 1..FULL_BLOCK_BYTES) if (ENCODED_BLOCK_SIZES[size] == chars) return size
        throw IllegalArgumentException("invalid base58 block length $chars")
    }
}
