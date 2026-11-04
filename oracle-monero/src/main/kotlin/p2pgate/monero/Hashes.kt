package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256

/**
 * Address-bound hashes (`phase-0-monero-encoding.md` §4.1, §4.2). Both reject
 * integrated addresses; only the 69-byte standard/subaddress form is
 * hashable. The two domains are distinct on purpose — no cross-protocol
 * interpretation of the same bytes.
 */
object Hashes {

    val ADDRESS_DOMAIN = "ergo-intent/monero-address/v1".encodeToByteArray()
    val RECIPIENT_DOMAIN = "ergo-intent/monero-recipient/v1".encodeToByteArray()

    const val INVOICE_ID_SIZE = 32
    const val DEAL_NONCE_SIZE = 16

    /** `blake2b256(ADDRESS_DOMAIN || 69B address || 32B invoice_id)` — intents side. */
    fun addressHash(info: MoneroAddressInfo, invoiceId: ByteArray): ByteArray {
        requireHashable(info)
        require(invoiceId.size == INVOICE_ID_SIZE) { "invoiceId must be $INVOICE_ID_SIZE bytes, got ${invoiceId.size}" }
        return Blake2b256.digest(ADDRESS_DOMAIN, info.bytes, invoiceId)
    }

    /**
     * `blake2b256(RECIPIENT_DOMAIN || 69B address || 16B deal_nonce || u64be amount)` —
     * commits to the full payment expectation: address, nonce and amount
     * (owner decision 2026-10-24; the domain was renamed off the `p2pgate/`
     * prefix at the same time).
     */
    fun recipientHash(info: MoneroAddressInfo, dealNonce: ByteArray, amountPiconero: ULong): ByteArray {
        requireHashable(info)
        require(dealNonce.size == DEAL_NONCE_SIZE) { "dealNonce must be $DEAL_NONCE_SIZE bytes, got ${dealNonce.size}" }
        return Blake2b256.digest(RECIPIENT_DOMAIN, info.bytes, dealNonce, u64be(amountPiconero))
    }

    internal fun u64be(value: ULong): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) out[i] = (value shr (56 - 8 * i)).toByte()
        return out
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
