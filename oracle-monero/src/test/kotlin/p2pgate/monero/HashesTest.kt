package p2pgate.monero

import p2pgate.dealprotocol.Blake2b256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Spec §8.3: hash vectors, salt sensitivity, proof messages, hash primitives. */
class HashesTest {

    @Test
    fun `every hash vector matches`() {
        for (vector in TestVectors.section("hashes")) {
            val name = vector.str("name")
            val info = MoneroAddress.decodeAddress(vector.str("address"))
            val invoiceId = hexToBytes(vector.str("invoice"))
            val dealNonce = hexToBytes(vector.str("nonce"))
            val amount = vector.str("amount").toULong()
            assertEquals(vector.str("addressHash"), Hashes.addressHash(info, invoiceId).toHex(), name)
            assertEquals(vector.str("recipientHash"), Hashes.recipientHash(info, dealNonce, amount).toHex(), name)
        }
    }

    @Test
    fun `different nonce invoice or amount changes the hash`() {
        val vector = TestVectors.byName("hashes", "mainnet-standard-1")
        val info = MoneroAddress.decodeAddress(vector.str("address"))
        val invoiceId = hexToBytes(vector.str("invoice"))
        val dealNonce = hexToBytes(vector.str("nonce"))
        val amount = vector.str("amount").toULong()

        val otherInvoice = invoiceId.copyOf()
        otherInvoice[0] = (otherInvoice[0].toInt() xor 1).toByte()
        assertNotEquals(
            Hashes.addressHash(info, invoiceId).toHex(),
            Hashes.addressHash(info, otherInvoice).toHex(),
        )

        val otherNonce = dealNonce.copyOf()
        otherNonce[0] = (otherNonce[0].toInt() xor 1).toByte()
        assertNotEquals(
            Hashes.recipientHash(info, dealNonce, amount).toHex(),
            Hashes.recipientHash(info, otherNonce, amount).toHex(),
        )

        assertNotEquals(
            Hashes.recipientHash(info, dealNonce, amount).toHex(),
            Hashes.recipientHash(info, dealNonce, amount + 1uL).toHex(),
        )
    }

    @Test
    fun `message vectors match exactly`() {
        val intent = TestVectors.byName("messages", "intent-invoice")
        val intentMessage = ProofMessage.proofMessage(hexToBytes(intent.str("input")))
        assertEquals(intent.str("message"), intentMessage)
        assertEquals(94, intentMessage.length)

        val deal = TestVectors.byName("messages", "p2pgate-deal")
        val dealMessage = ProofMessage.dealProofMessage(hexToBytes(deal.str("input")))
        assertEquals(deal.str("message"), dealMessage)
        assertEquals(90, dealMessage.length)
    }

    @Test
    fun `messages are lowercase ASCII without newline or NUL`() {
        for (vector in TestVectors.section("messages")) {
            val message = vector.str("message")
            assertTrue(message.all { it.code in 1..127 }, vector.str("name"))
            assertTrue(message.none { it == '\n' || it == '\r' }, vector.str("name"))
            val hexPart = message.substringAfterLast(':')
            assertEquals(64, hexPart.length, vector.str("name"))
            assertTrue(hexPart.all { it in '0'..'9' || it in 'a'..'f' }, vector.str("name"))
        }
    }

    @Test
    fun `blake2b256 and keccak256 primitive vectors match`() {
        assertEquals(
            "0e5751c026e543b2e8ab2eb06099daa1d1e5df47778f7787faab45cdf12fe3a8",
            Blake2b256.digest(ByteArray(0)).toHex(),
        )
        assertEquals(
            "bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319",
            Blake2b256.digest("abc".encodeToByteArray()).toHex(),
        )
        assertEquals(
            "c5d2460186f7233c927e7db2dcc703c0e500b653ca82273b7bfad8045d85a470",
            Keccak256.digest(ByteArray(0)).toHex(),
        )
        assertEquals(
            "4e03657aea45a94fc7d47ba826c8d667c0d1e6e33a64a036ec44f58fa12d6c45",
            Keccak256.digest("abc".encodeToByteArray()).toHex(),
        )
    }
}
