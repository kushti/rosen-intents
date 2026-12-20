package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256

/**
 * Address-bound hashes (`specs/monero-implementation.md` §2.2 and §3.2). Integrated
 * addresses are rejected; only the 69-byte standard/subaddress form is hashable.
 */
object Hashes {

    val ADDRESS_DOMAIN = "ergo-intent/monero-address/v1".encodeToByteArray()
    const val INVOICE_ID_SIZE = 32

    /** `blake2b256(ADDRESS_DOMAIN || 69B address || 32B invoice_id)`. */
    fun addressHash(info: MoneroAddressInfo, invoiceId: ByteArray): ByteArray {
        requireHashable(info)
        require(invoiceId.size == INVOICE_ID_SIZE) { "invoiceId must be $INVOICE_ID_SIZE bytes, got ${invoiceId.size}" }
        return Blake2b256.digest(ADDRESS_DOMAIN, info.bytes, invoiceId)
    }

    private fun requireHashable(info: MoneroAddressInfo) {
        require(info.kind != AddressKind.INTEGRATED) { "integrated addresses are not hashable" }
        require(info.bytes.size == MoneroAddress.STANDARD_SIZE) {
            "address bytes must be ${MoneroAddress.STANDARD_SIZE} bytes, got ${info.bytes.size}"
        }
    }
}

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
    fun digit(c: Char): Int {
        val v = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("invalid hex character '$c'")
        }
        return v
    }
    return ByteArray(s.length / 2) { i -> (digit(s[i * 2]) shl 4 or digit(s[i * 2 + 1])).toByte() }
}
