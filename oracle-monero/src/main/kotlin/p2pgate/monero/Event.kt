package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256

/**
 * Intents payment event (`specs/monero-implementation.md` §3.2): 142 bytes,
 * `eventId = blake2b256(eventBytes)`. The `network` byte and `addressHash`
 * are derived from the decoded address, so a network/prefix mismatch is
 * unrepresentable. Amounts are unsigned 64-bit (`ULong`), big-endian, and
 * must be greater than zero. The txid is the daemon's hex string decoded
 * with no byte reversal.
 */
object Event {

    val EVENT_DOMAIN = "ergo-intent/monero-event/v1".encodeToByteArray()

    const val EVENT_SIZE = 142
    const val TXID_SIZE = 32

    const val VERSION_OFFSET = 27
    const val EVENT_TYPE_OFFSET = 28
    const val NETWORK_OFFSET = 29
    const val ADDRESS_HASH_OFFSET = 30
    const val INVOICE_OFFSET = 62
    const val TXID_OFFSET = 94
    const val AMOUNT_OFFSET = 126
    const val HEIGHT_OFFSET = 134

    fun eventBytes(
        address: MoneroAddressInfo,
        version: Int,
        eventType: Int,
        invoiceId: ByteArray,
        txid: ByteArray,
        amountPiconero: ULong,
        blockHeight: ULong,
    ): ByteArray {
        require(version in 0..255) { "version must be a uint8, got $version" }
        require(eventType in 0..255) { "eventType must be a uint8, got $eventType" }
        require(txid.size == TXID_SIZE) { "txid must be $TXID_SIZE bytes, got ${txid.size}" }
        require(amountPiconero > 0uL) { "amount must be positive" }
        val addressHash = Hashes.addressHash(address, invoiceId)
        val out = ByteArray(EVENT_SIZE)
        EVENT_DOMAIN.copyInto(out, 0)
        out[VERSION_OFFSET] = version.toByte()
        out[EVENT_TYPE_OFFSET] = eventType.toByte()
        out[NETWORK_OFFSET] = address.network.eventCode.toByte()
        addressHash.copyInto(out, ADDRESS_HASH_OFFSET)
        invoiceId.copyInto(out, INVOICE_OFFSET)
        txid.copyInto(out, TXID_OFFSET)
        putU64(out, AMOUNT_OFFSET, amountPiconero)
        putU64(out, HEIGHT_OFFSET, blockHeight)
        return out
    }

    fun eventId(eventBytes: ByteArray): ByteArray {
        require(eventBytes.size == EVENT_SIZE) { "event must be $EVENT_SIZE bytes, got ${eventBytes.size}" }
        return Blake2b256.digest(eventBytes)
    }

    internal fun putU64(out: ByteArray, offset: Int, value: ULong) {
        for (i in 0 until 8) out[offset + i] = (value shr (56 - 8 * i)).toByte()
    }

    internal fun u64(bytes: ByteArray, offset: Int): ULong {
        var value = 0uL
        for (i in 0 until 8) value = (value shl 8) or (bytes[offset + i].toInt() and 0xff).toULong()
        return value
    }
}
