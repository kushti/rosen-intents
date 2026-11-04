package p2pgate.monero.verifier

internal fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xff
        out[i * 2] = digits[v shr 4]
        out[i * 2 + 1] = digits[v and 0xf]
    }
    return String(out)
}

internal fun hexToBytes(s: String): ByteArray {
    require(s.length % 2 == 0) { "hex string must have even length, got ${s.length}" }
    fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalArgumentException("invalid hex character '$c'")
    }
    return ByteArray(s.length / 2) { i -> (digit(s[i * 2]) shl 4 or digit(s[i * 2 + 1])).toByte() }
}
