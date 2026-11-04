package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256

/**
 * p2pgate deal terms v2 (XMR), `phase-0-monero-encoding.md` §4.5: the v1
 * field order with `version=0x02`, `asset=0x03` (XMR), `srcChainId=0x03`
 * (Monero), plus `recipientHash` appended at offset 108 — 140 bytes total.
 * `dealId = blake2b256(encode())`. Amounts are unsigned 64-bit (`ULong`);
 * `amount` must be greater than zero. The full Monero address is NOT in the
 * serialization, only [recipientHash] (§4.2).
 */
class DealTermsV2(
    val dealNonce: ByteArray,
    val amount: ULong,
    val fiatAmount: ULong,
    val fiatCurrency: ByteArray,
    val buyerPubKey: ByteArray,
    val sellerPubKey: ByteArray,
    val quoteExpiry: Long,
    val recipientHash: ByteArray,
) {

    val version: Int = VERSION

    /** `blake2b256(encode())` — 32 bytes; the vault's R4 and the oracle's R4. */
    val dealId: ByteArray get() = Blake2b256.digest(encode())

    fun encode(): ByteArray {
        validate()
        val out = ByteArray(ENCODED_SIZE)
        out[0] = VERSION.toByte()
        dealNonce.copyInto(out, 1)
        out[17] = ASSET_XMR.toByte()
        out[18] = SRC_CHAIN_MONERO.toByte()
        Event.putU64(out, 19, amount)
        Event.putU64(out, 27, fiatAmount)
        fiatCurrency.copyInto(out, 35)
        buyerPubKey.copyInto(out, 38)
        sellerPubKey.copyInto(out, 71)
        putU32(out, 104, quoteExpiry)
        recipientHash.copyInto(out, 108)
        return out
    }

    /** True when [recipientHash] binds [address] under this deal's nonce and amount (§4.2). */
    fun validateRecipient(address: MoneroAddressInfo): Boolean =
        recipientHash.contentEquals(Hashes.recipientHash(address, dealNonce, amount))

    private fun validate() {
        require(dealNonce.size == NONCE_SIZE) { "dealNonce must be $NONCE_SIZE bytes, got ${dealNonce.size}" }
        require(amount > 0uL) { "amount must be positive" }
        require(iso4217(fiatCurrency)) { "fiatCurrency must be 3 uppercase ASCII letters (ISO-4217)" }
        requireCompressedKey(buyerPubKey, "buyerPubKey")
        requireCompressedKey(sellerPubKey, "sellerPubKey")
        require(quoteExpiry >= 0 && quoteExpiry <= 0xFFFF_FFFFL) {
            "quoteExpiry must be a uint32, got $quoteExpiry"
        }
        require(recipientHash.size == RECIPIENT_HASH_SIZE) {
            "recipientHash must be $RECIPIENT_HASH_SIZE bytes, got ${recipientHash.size}"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is DealTermsV2 &&
            dealNonce.contentEquals(other.dealNonce) &&
            amount == other.amount &&
            fiatAmount == other.fiatAmount &&
            fiatCurrency.contentEquals(other.fiatCurrency) &&
            buyerPubKey.contentEquals(other.buyerPubKey) &&
            sellerPubKey.contentEquals(other.sellerPubKey) &&
            quoteExpiry == other.quoteExpiry &&
            recipientHash.contentEquals(other.recipientHash)

    override fun hashCode(): Int {
        var result = dealNonce.contentHashCode()
        result = 31 * result + amount.hashCode()
        result = 31 * result + fiatAmount.hashCode()
        result = 31 * result + fiatCurrency.contentHashCode()
        result = 31 * result + buyerPubKey.contentHashCode()
        result = 31 * result + sellerPubKey.contentHashCode()
        result = 31 * result + quoteExpiry.hashCode()
        result = 31 * result + recipientHash.contentHashCode()
        return result
    }

    override fun toString(): String =
        "DealTermsV2(version=$VERSION, amount=$amount, fiatAmount=$fiatAmount, quoteExpiry=$quoteExpiry)"

    companion object {
        const val VERSION: Int = 2
        const val ENCODED_SIZE: Int = 140
        const val ASSET_XMR: Int = 0x03
        const val SRC_CHAIN_MONERO: Int = 0x03
        const val NONCE_SIZE: Int = 16
        const val PUBKEY_SIZE: Int = 33
        const val CURRENCY_SIZE: Int = 3
        const val RECIPIENT_HASH_SIZE: Int = 32

        fun decode(bytes: ByteArray): DealTermsV2 {
            require(bytes.size == ENCODED_SIZE) {
                "deal terms v2 must be exactly $ENCODED_SIZE bytes, got ${bytes.size}"
            }
            require(bytes[0].toInt() and 0xff == VERSION) {
                "unsupported deal terms version 0x%02x (expected 0x%02x)".format(bytes[0], VERSION)
            }
            require(bytes[17].toInt() and 0xff == ASSET_XMR) { "asset must be 0x%02x (XMR)".format(ASSET_XMR) }
            require(bytes[18].toInt() and 0xff == SRC_CHAIN_MONERO) {
                "srcChainId must be 0x%02x (Monero)".format(SRC_CHAIN_MONERO)
            }
            return DealTermsV2(
                dealNonce = bytes.copyOfRange(1, 17),
                amount = Event.u64(bytes, 19),
                fiatAmount = Event.u64(bytes, 27),
                fiatCurrency = bytes.copyOfRange(35, 38),
                buyerPubKey = bytes.copyOfRange(38, 71),
                sellerPubKey = bytes.copyOfRange(71, 104),
                quoteExpiry = u32(bytes, 104),
                recipientHash = bytes.copyOfRange(108, 140),
            ).also { it.validate() }
        }

        internal fun putU32(out: ByteArray, offset: Int, value: Long) {
            for (i in 0 until 4) out[offset + i] = (value shr (24 - 8 * i)).toByte()
        }

        internal fun u32(bytes: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 0 until 4) value = (value shl 8) or (bytes[offset + i].toLong() and 0xff)
            return value
        }

        internal fun requireCompressedKey(key: ByteArray, field: String) {
            require(key.size == PUBKEY_SIZE) { "$field must be $PUBKEY_SIZE bytes (compressed secp256k1), got ${key.size}" }
            val prefix = key[0].toInt() and 0xff
            require(prefix == 0x02 || prefix == 0x03) {
                "$field must be a compressed secp256k1 point (0x02/0x03 prefix), got 0x%02x".format(prefix)
            }
        }

        internal fun iso4217(currency: ByteArray): Boolean =
            currency.size == CURRENCY_SIZE && currency.all { it in 'A'.code.toByte()..'Z'.code.toByte() }
    }
}
