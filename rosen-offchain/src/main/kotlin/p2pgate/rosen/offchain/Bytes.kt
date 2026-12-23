package p2pgate.rosen.offchain

import java.nio.ByteBuffer

fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val value = this[i].toInt() and 0xff
        out[i * 2] = digits[value ushr 4]
        out[i * 2 + 1] = digits[value and 0xf]
    }
    return String(out)
}

fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0) { "hex string must have an even length" }
    fun digit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalArgumentException("invalid hex character '$c'")
    }
    return ByteArray(length / 2) { (digit(this[it * 2]) shl 4 or digit(this[it * 2 + 1])).toByte() }
}

fun ByteArray.requireSize(size: Int, field: String): ByteArray = apply {
    require(this.size == size) { "$field must be $size bytes, got ${this.size}" }
}

internal fun ByteArray.unsigned32(): ByteArray {
    val raw = this
    val payload = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    require(payload.size <= 32) { "integer does not fit in 32 bytes" }
    return ByteArray(32 - payload.size) + payload
}


internal fun longBytes(value: Long): ByteArray = ByteBuffer.allocate(8).putLong(value).array()

internal fun ByteArray?.toLongValue(): Long? = this?.let { ByteBuffer.wrap(it).long }
