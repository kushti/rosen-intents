package p2pgate.monero

import kotlinx.serialization.json.JsonNull
import p2pgate.dealprotocol.DealTerms
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec §8.4 (deal-terms half): v2 vectors, legacy v1 vector, cross-decoder rejection. */
class DealTermsV2Test {

    private fun xmrVector(name: String) = TestVectors.byName("dealTerms", name)

    private fun buildTerms(vector: kotlinx.serialization.json.JsonObject): DealTermsV2 = DealTermsV2(
        dealNonce = hexToBytes(vector.str("nonce")),
        amount = vector.str("amount").toULong(),
        fiatAmount = vector.str("fiatAmount").toULong(),
        fiatCurrency = vector.str("fiatCurrency").encodeToByteArray(),
        buyerPubKey = hexToBytes(vector.str("buyerPubKey")),
        sellerPubKey = hexToBytes(vector.str("sellerPubKey")),
        quoteExpiry = vector.long("quoteExpiry"),
        recipientHash = hexToBytes(vector.str("recipientHash")),
    )

    @Test
    fun `both xmr v2 vectors match bytes and deal id`() {
        for (name in listOf("xmr-v2-stagenet", "xmr-v2-mainnet")) {
            val vector = xmrVector(name)
            val terms = buildTerms(vector)
            val encoded = terms.encode()
            assertEquals(DealTermsV2.ENCODED_SIZE, encoded.size, name)
            assertEquals(vector.str("bytes"), encoded.toHex(), name)
            assertEquals(vector.str("dealId"), terms.dealId.toHex(), name)
            assertEquals(terms, DealTermsV2.decode(encoded), "$name decode round-trip")
        }
    }

    @Test
    fun `v2 vector validates against its bound address`() {
        for (name in listOf("xmr-v2-stagenet", "xmr-v2-mainnet")) {
            val vector = xmrVector(name)
            val terms = buildTerms(vector)
            val info = MoneroAddress.decodeAddress(vector.str("address"))
            assertTrue(terms.validateRecipient(info), name)
        }
    }

    @Test
    fun `usdt v1 legacy vector is unchanged`() {
        val vector = xmrVector("usdt-v1-legacy")
        assertTrue(vector.getValue("address") is JsonNull)
        assertTrue(vector.getValue("recipientHash") is JsonNull)
        val terms = DealTerms(
            dealNonce = hexToBytes(vector.str("nonce")),
            asset = 1,
            srcChainId = 1,
            amount = vector.str("amount").toLong(),
            fiatAmount = vector.str("fiatAmount").toLong(),
            fiatCurrency = vector.str("fiatCurrency").encodeToByteArray(),
            buyerPubKey = hexToBytes(vector.str("buyerPubKey")),
            sellerPubKey = hexToBytes(vector.str("sellerPubKey")),
            quoteExpiry = vector.long("quoteExpiry"),
        )
        assertEquals(DealTerms.ENCODED_SIZE, terms.encode().size)
        assertEquals(vector.str("bytes"), terms.encode().toHex())
        assertEquals(vector.str("dealId"), terms.dealId.toHex())
    }

    @Test
    fun `recipient hash mismatch rejected`() {
        val vector = xmrVector("xmr-v2-stagenet")
        val terms = buildTerms(vector)
        // Bound to the stagenet subaddress; a different address must not validate.
        val other = TestVectors.byName("addresses", "mainnet-standard-1")
        assertFalse(terms.validateRecipient(MoneroAddress.decodeAddress(other.str("address"))))
        // Same address, wrong nonce: the recipient hash no longer matches.
        val wrongNonce = DealTermsV2(
            dealNonce = ByteArray(16),
            amount = terms.amount,
            fiatAmount = terms.fiatAmount,
            fiatCurrency = terms.fiatCurrency,
            buyerPubKey = terms.buyerPubKey,
            sellerPubKey = terms.sellerPubKey,
            quoteExpiry = terms.quoteExpiry,
            recipientHash = terms.recipientHash,
        )
        val bound = MoneroAddress.decodeAddress(vector.str("address"))
        assertFalse(wrongNonce.validateRecipient(bound))
        // Same address and nonce, wrong amount: the recipient hash commits to
        // the amount too (phase-0 §4.2, 2026-10-24).
        val wrongAmount = DealTermsV2(
            dealNonce = terms.dealNonce,
            amount = terms.amount + 1uL,
            fiatAmount = terms.fiatAmount,
            fiatCurrency = terms.fiatCurrency,
            buyerPubKey = terms.buyerPubKey,
            sellerPubKey = terms.sellerPubKey,
            quoteExpiry = terms.quoteExpiry,
            recipientHash = terms.recipientHash,
        )
        assertFalse(wrongAmount.validateRecipient(bound))
    }

    @Test
    fun `v1 decoder rejects 140-byte v2 bytes`() {
        val v2bytes = hexToBytes(xmrVector("xmr-v2-stagenet").str("bytes"))
        assertFailsWith<IllegalArgumentException> { DealTerms.decode(v2bytes) }
    }

    @Test
    fun `v2 decoder rejects 108-byte v1 bytes`() {
        val v1bytes = hexToBytes(xmrVector("usdt-v1-legacy").str("bytes"))
        assertFailsWith<IllegalArgumentException> { DealTermsV2.decode(v1bytes) }
    }

    @Test
    fun `version confusion rejected both ways`() {
        // v2 layout with version 0x01.
        val v2bytes = hexToBytes(xmrVector("xmr-v2-stagenet").str("bytes"))
        val v2asV1 = v2bytes.copyOf()
        v2asV1[0] = 0x01
        assertFailsWith<IllegalArgumentException> { DealTermsV2.decode(v2asV1) }
        // v1 layout with version 0x02.
        val v1bytes = hexToBytes(xmrVector("usdt-v1-legacy").str("bytes"))
        val v1asV2 = v1bytes.copyOf()
        v1asV2[0] = 0x02
        assertFailsWith<IllegalArgumentException> { DealTerms.decode(v1asV2) }
    }

    @Test
    fun `serialization contains neither the address string nor the address bytes`() {
        for (name in listOf("xmr-v2-stagenet", "xmr-v2-mainnet")) {
            val vector = xmrVector(name)
            val encoded = hexToBytes(vector.str("bytes"))
            val address = vector.str("address")
            val info = MoneroAddress.decodeAddress(address)
            assertFalse(encoded.containsSubarray(address.encodeToByteArray()), "$name ascii address")
            assertFalse(encoded.containsSubarray(info.bytes), "$name 69-byte address")
        }
    }

    @Test
    fun `u64 amount above Long MAX encodes as 8 unsigned bytes`() {
        val vector = xmrVector("xmr-v2-stagenet")
        val terms = DealTermsV2(
            dealNonce = hexToBytes(vector.str("nonce")),
            amount = 1uL shl 63,
            fiatAmount = vector.str("fiatAmount").toULong(),
            fiatCurrency = vector.str("fiatCurrency").encodeToByteArray(),
            buyerPubKey = hexToBytes(vector.str("buyerPubKey")),
            sellerPubKey = hexToBytes(vector.str("sellerPubKey")),
            quoteExpiry = vector.long("quoteExpiry"),
            recipientHash = hexToBytes(vector.str("recipientHash")),
        )
        val encoded = terms.encode()
        assertEquals("8000000000000000", encoded.copyOfRange(19, 27).toHex())
        assertEquals(1uL shl 63, DealTermsV2.decode(encoded).amount)
    }
}
