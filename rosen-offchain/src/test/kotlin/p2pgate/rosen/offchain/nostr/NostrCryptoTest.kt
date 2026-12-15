package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class NostrCryptoTest {
    @Test
    fun `BIP340 official vector zero`() {
        val secret = BigInteger.valueOf(3)
        val message = ByteArray(32)
        val publicKey = Bip340.publicKey(secret)
        assertEquals("f9308a019258c31049344f85f89d5229b531c845836f99b08601f113bce036f9", publicKey.toHex())
        val signature = Bip340.sign(secret, message, ByteArray(32))
        assertEquals(
            "e907831f80848d1069a5371b402410364bdf1c5f8307b0084c55f1ce2dca821525f66a4a85ea8b71e482a74f382d2ce5ebeee8fdb2172f477df4900d310536c0",
            signature.toHex(),
        )
        assertTrue(Bip340.verify(publicKey, message, signature))
        assertFalse(Bip340.verify(publicKey, ByteArray(32) { 1 }, signature))
    }

    @Test
    fun `NIP44 official encryption vector and padding boundaries`() {
        val nonce = ByteArray(32).also { it[31] = 1 }
        val payload = Nip44.encrypt("a".encodeToByteArray(), BigInteger.ONE, Bip340.publicKey(BigInteger.TWO), nonce)
        assertEquals(
            "AgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABee0G5VSK0/9YypIObAtDKfYEAjD35uVkHyB0F4DwrcNaCXlCWZKaArsGrY6M9wnuTMxWfp1RTN9Xga8no+kF5Vsb",
            payload,
        )
        assertEquals("a", Nip44.decryptToString(payload, BigInteger.TWO, Bip340.publicKey(BigInteger.ONE)))
        assertEquals(65536, Nip44.paddedLength(65535))
        assertEquals(65536, Nip44.paddedLength(65536))
        assertEquals(81920, Nip44.paddedLength(65537))
    }

    @Test
    fun `Nostr event id and signature are verified`() {
        val event = NostrEvent.sign(BigInteger.ONE, 1_700_000_000, 7100, listOf(listOf("d", "pool")), "hello")
        assertTrue(event.verify())
        assertFalse(event.copy(content = "changed").verify())
        assertEquals(event, NostrEvent.parse(event.json()))
    }

    @Test
    fun `NIP59 round trip authenticates seal and rumor`() {
        val sender = BigInteger.ONE
        val recipient = BigInteger.TWO
        val rumor = NostrEvent.unsigned(Bip340.publicKey(sender), 100, 24105, emptyList(), "private")
        val wrap = Nip59.wrap(rumor, sender, Bip340.publicKey(recipient), 99, ephemeral = true, expiration = 120)
        assertEquals(21059, wrap.kind)
        assertEquals(rumor, Nip59.unwrap(wrap, recipient))
        assertFails { Nip59.unwrap(wrap, BigInteger.valueOf(3)) }
        assertFailsWith<IllegalArgumentException> { Nip59.unwrap(wrap.copy(sig = "00".repeat(64)), recipient) }
    }
}
