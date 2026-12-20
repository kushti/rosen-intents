package p2pgate.monero.verifier

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Operator key storage (`specs/monero-implementation.md` §6): the p2pgate KeyVault
 * format applied to a single 32-byte secp256k1 secret. The vector was produced
 * independently with Python
 * (`hashlib.pbkdf2_hmac("sha512", …)` + `cryptography`'s AES-256-GCM, header as
 * AAD) and is frozen here.
 */
class KeystoreSpec {

    private val passphrase = "monero-oracle-test-vector".toCharArray()
    private val salt = ByteArray(32) { it.toByte() }
    private val iv = ByteArray(12) { (it * 3).toByte() }
    private val secret = ByteArray(32) { (0xff - it).toByte() }

    /** salt=00..1f, iv=(i*3)&0xff, iterations=210000, secret=ff..e0. */
    private val expectedEnvelopeHex =
        "4d564b45590100033450000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f" +
            "000306090c0f1215181b1e217e2bdd2534a786320b9132cc9c13d19f290d141b7d3f178fb4b838d0632" +
            "855d4ed02ab2f35e88b13c61ba58a606dd740"

    @Test
    fun `seal matches the fixed vector and unseal round-trips`() {
        val envelope = Keystore.seal(secret, passphrase, salt, iv, Keystore.DEFAULT_ITERATIONS)
        assertEquals(expectedEnvelopeHex, envelope.toHex())
        assertTrue(secret.contentEquals(Keystore.unseal(envelope, passphrase)))
    }

    @Test
    fun `a wrong passphrase is rejected`() {
        val envelope = Keystore.seal(secret, passphrase, salt, iv, Keystore.DEFAULT_ITERATIONS)
        assertFailsWith<Keystore.UnlockFailed> { Keystore.unseal(envelope, "wrong passphrase".toCharArray()) }
    }

    @Test
    fun `a tampered header (lowered iteration count) is rejected by the AAD`() {
        val envelope = Keystore.seal(secret, passphrase, salt, iv, Keystore.DEFAULT_ITERATIONS)
        envelope[8] = (envelope[8] - 1).toByte() // iterations live at bytes 6..9
        assertFailsWith<Keystore.UnlockFailed> { Keystore.unseal(envelope, passphrase) }
    }

    @Test
    fun `write then read round-trips and the file is rw------- before any byte lands`(@TempDir dir: File) {
        val file = File(dir, "oracle.keystore")
        val randomSecret = ByteArray(32) { (it * 29 + 11).toByte() }
        Keystore.write(file, passphrase, randomSecret)
        assertTrue(randomSecret.contentEquals(Keystore.readSecret(file, passphrase)))

        val perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath()))
        assertEquals("rw-------", perms)
    }

    @Test
    fun `refusing to overwrite an existing key file`(@TempDir dir: File) {
        val file = File(dir, "oracle.keystore")
        Keystore.write(file, passphrase, secret)
        assertFailsWith<Keystore.UnlockFailed> { Keystore.write(file, passphrase, secret) }
    }
}
