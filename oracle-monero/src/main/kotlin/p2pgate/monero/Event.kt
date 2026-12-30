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

    /**
     * Digest of a deal paid by 2 to [MAX_SET_PAYMENTS] Monero transactions.
     * Layout: domain (31) | count (1) | network (1) | addressHash (32) |
     * dealId (32) | committed amount u64 BE (8) | per payment, sorted by txid
     * as unsigned bytes: txid (32) | inclusion height u64 BE (8).
     * Length is 105 + 40n, so it can never collide with the 142-byte single
     * event. The amount is the amount the deal commits to, not the sum paid.
     * A single payment keeps the 142-byte event above and is refused here.
     */
    val EVENT_SET_DOMAIN = "ergo-intent/monero-event-set/v1".encodeToByteArray()

    const val MAX_SET_PAYMENTS = 4
    const val EVENT_SET_HEADER_SIZE = 105
    const val EVENT_SET_ITEM_SIZE = 40

    class SetPayment(val txid: ByteArray, val blockHeight: ULong)

    /** Unsigned lexicographic order of txids, as used by [eventSetBytes]. */
    val TXID_ORDER: Comparator<ByteArray> = Comparator { a, b ->
        var result = 0
        var i = 0
        while (result == 0 && i < minOf(a.size, b.size)) {
            result = (a[i].toInt() and 0xff).compareTo(b[i].toInt() and 0xff)
            i++
        }
        if (result != 0) result else a.size.compareTo(b.size)
    }

    fun eventSetBytes(
        address: MoneroAddressInfo,
        invoiceId: ByteArray,
        amountPiconero: ULong,
        payments: List<SetPayment>,
    ): ByteArray = eventSetBytes(address.network.eventCode, Hashes.addressHash(address, invoiceId), invoiceId, amountPiconero, payments)

    fun eventSetBytes(
        networkCode: Int,
        addressHash: ByteArray,
        invoiceId: ByteArray,
        amountPiconero: ULong,
        payments: List<SetPayment>,
    ): ByteArray {
        require(networkCode in 0..255) { "network must be a uint8, got $networkCode" }
        require(addressHash.size == 32) { "addressHash must be 32 bytes, got ${addressHash.size}" }
        require(invoiceId.size == 32) { "dealId must be 32 bytes, got ${invoiceId.size}" }
        require(amountPiconero > 0uL) { "amount must be positive" }
        require(payments.size in 2..MAX_SET_PAYMENTS) { "a payment set has 2 to $MAX_SET_PAYMENTS payments, got ${payments.size}" }
        payments.forEach { require(it.txid.size == TXID_SIZE) { "txid must be $TXID_SIZE bytes, got ${it.txid.size}" } }
        val sorted = payments.sortedWith { a, b -> TXID_ORDER.compare(a.txid, b.txid) }
        for (i in 1 until sorted.size) require(!sorted[i - 1].txid.contentEquals(sorted[i].txid)) { "duplicate txid in payment set" }
        val out = ByteArray(EVENT_SET_HEADER_SIZE + EVENT_SET_ITEM_SIZE * sorted.size)
        var offset = 0
        EVENT_SET_DOMAIN.copyInto(out, offset); offset += EVENT_SET_DOMAIN.size
        out[offset++] = sorted.size.toByte()
        out[offset++] = networkCode.toByte()
        addressHash.copyInto(out, offset); offset += 32
        invoiceId.copyInto(out, offset); offset += 32
        putU64(out, offset, amountPiconero); offset += 8
        for (payment in sorted) {
            payment.txid.copyInto(out, offset); offset += TXID_SIZE
            putU64(out, offset, payment.blockHeight); offset += 8
        }
        check(offset == out.size)
        return out
    }

    fun eventSetId(eventSetBytes: ByteArray): ByteArray {
        val count = (eventSetBytes.size - EVENT_SET_HEADER_SIZE) / EVENT_SET_ITEM_SIZE
        require(
            eventSetBytes.size >= EVENT_SET_HEADER_SIZE &&
                (eventSetBytes.size - EVENT_SET_HEADER_SIZE) % EVENT_SET_ITEM_SIZE == 0 && count in 2..MAX_SET_PAYMENTS,
        ) { "event set has an invalid length ${eventSetBytes.size}" }
        require(eventSetBytes[EVENT_SET_DOMAIN.size].toInt() == count) { "event set count byte does not match its length" }
        return Blake2b256.digest(eventSetBytes)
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
