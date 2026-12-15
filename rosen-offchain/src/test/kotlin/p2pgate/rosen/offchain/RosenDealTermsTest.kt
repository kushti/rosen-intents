package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import p2pgate.contracts.SigmaBridge

class RosenDealTermsTest {
    @Test
    fun `canonical vector matches independent encoding and RID1 hash`() {
        val terms = vectorTerms()
        val encoded = terms.encode()
        assertEquals(297, encoded.size)
        assertEquals(EXPECTED_TERMS_HEX, encoded.toHex())
        assertEquals("ef6dce01c445ac29a366f38ceaa98350b30b1570020a5d34d8eaa27954546a6d", terms.dealId.toHex())
        assertContentEquals(SigmaBridge.blake2b256("RID1".toByteArray(), encoded), terms.dealId)
        assertEquals(terms, RosenDealTerms.decode(encoded, 1_000_000L))
    }

    @Test
    fun `decoder rejects trailing bytes and invalid policy`() {
        val encoded = vectorTerms().encode()
        assertFailsWith<IllegalArgumentException> { RosenDealTerms.decode(encoded + 1, 1_000_000L) }
        assertFailsWith<IllegalArgumentException> { RosenDealTerms.decode(encoded, 1_000_001L) }
        val negativeChain = encoded.copyOf().also { it[41] = -1 }
        assertFailsWith<IllegalArgumentException> { RosenDealTerms.decode(negativeChain, 1_000_000L) }
    }

    @Test
    fun `signature payloads are byte exact`() {
        val terms = vectorTerms()
        val pool = ByteArray(32) { 2 }
        val digest = ByteArray(32) { 9 }
        assertContentEquals("RIS1".toByteArray() + terms.encode(), RosenProtocol.serviceMessage(terms.encode()))
        assertContentEquals("RIA1".toByteArray() + pool + terms.dealId, RosenProtocol.preDealMessage(pool, terms.dealId))
        assertContentEquals(
            "RIP1".toByteArray() + pool + terms.dealId + 0 + digest + longBytes(1000),
            RosenProtocol.paymentMessage(pool, terms.dealId, 0, digest, 1000),
        )
    }

    @Test
    fun `Schnorr signatures verify and reject mutation`() {
        val secret = BigInteger.ONE
        val message = RosenProtocol.serviceMessage(vectorTerms().encode())
        val signature = RosenSchnorr.signWithNonce(secret, message, BigInteger.ONE)
        assertEquals(65, signature.size)
        assertTrue(RosenSchnorr.verify(RosenSchnorr.publicKey(secret), message, signature))
        assertFalse(RosenSchnorr.verify(RosenSchnorr.publicKey(secret), message + 1, signature))
        assertFalse(RosenSchnorr.verify(RosenSchnorr.publicKey(BigInteger.TWO), message, signature))
        val randomSignature = RosenSchnorr.sign(secret, message)
        assertTrue(RosenSchnorr.verify(RosenSchnorr.publicKey(secret), message, randomSignature))
    }

    private fun longBytes(value: Long) = java.nio.ByteBuffer.allocate(8).putLong(value).array()

    companion object {
        fun vectorTerms() = RosenDealTerms(
            vaultId = ByteArray(32) { 1 },
            nonce = 7,
            sourceChain = 1,
            sourceAsset = ByteArray(32) { 21 },
            sourceAddress = "bc1q-source".toByteArray(),
            serviceDepositAddress = "xmr-service-deposit".toByteArray(),
            backupRecipientHash = ByteArray(32) { 7 },
            sourceAmount = 100_000,
            destinationChain = 2,
            destinationAsset = ByteArray(32) { 22 },
            receivingAddress = "xmr-receiver".toByteArray(),
            minimumReceiveAmount = 95_000,
            signedAt = 1_700_000_000,
            sourcePoolId = ByteArray(32) { 2 },
            destinationPoolId = ByteArray(32) { 3 },
            payoutAmount = 10_000,
            maxDisputeNanoErg = 2_000_000,
        )

        private const val EXPECTED_TERMS_HEX =
            "0101010101010101010101010101010101010101010101010101010101010101010000000000000007000000011515151515151515151515151515151515151515151515151515151515151515000b626331712d736f757263650013786d722d736572766963652d6465706f736974070707070707070707070707070707070707070707070707070707070707070700000000000186a0000000021616161616161616161616161616161616161616161616161616161616161616000c786d722d72656365697665720000000000017318000000006553f10002020202020202020202020202020202020202020202020202020202020202020303030303030303030303030303030303030303030303030303030303030303000000000000271000000000001e8480"
    }
}
