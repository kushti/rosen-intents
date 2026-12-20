package p2pgate.monero.verifier

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Operator signing-key storage (`specs/monero-implementation.md` §6): the p2pgate
 * `tui/buyer` `KeyVault` format applied to a single 32-byte secp256k1
 * secret (the TUI class is not a library, so it is re-implemented here).
 *
 * ## File format
 *
 * ```
 * "MVKEY"      5 bytes   magic
 * version      1 byte    1
 * iterations   4 bytes   big-endian PBKDF2 iteration count
 * salt        32 bytes   random per file
 * iv           12 bytes   random per write
 * ciphertext  48 bytes   AES-256-GCM over the 32-byte secret + 16-byte tag
 * ```
 *
 * AES-256-GCM, PBKDF2-HMAC-SHA512 at 210k rounds, the header through the IV
 * authenticated as AAD (a lowered iteration count or swapped salt fails the tag
 * check), `rw-------` set before the first byte is written. The passphrase
 * enters via `ORACLE_KEYSTORE_PASS`, never a file.
 */
object Keystore {

    /** Error for every failure mode: wrong passphrase, wrong file, tampered file. */
    class UnlockFailed(message: String) : Exception(message)

    private const val MAGIC = "MVKEY"
    private const val VERSION: Byte = 1
    private const val SALT_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val KEY_BITS = 256
    const val SECRET_BYTES = 32

    /** 210k iterations of PBKDF2-HMAC-SHA512 (the OWASP figure for SHA-512). */
    const val DEFAULT_ITERATIONS = 210_000

    /** Refuse absurd iteration counts read from a file (a tamper or a bug, not a choice). */
    private const val MAX_ITERATIONS = 10_000_000

    private val random = java.security.SecureRandom()

    // ------------------------------------------------------------------ write

    /**
     * Encrypts [secret] (32 raw bytes) under [passphrase] and writes the
     * envelope to [file] via a sibling temp file with owner-only permissions
     * set before the first byte is written.
     */
    fun write(
        file: File,
        passphrase: CharArray,
        secret: ByteArray,
        iterations: Int = DEFAULT_ITERATIONS,
        overwrite: Boolean = false,
    ) {
        require(secret.size == SECRET_BYTES) { "a secp256k1 secret is $SECRET_BYTES bytes, got ${secret.size}" }
        require(passphrase.isNotEmpty()) { "an empty passphrase encrypts nothing" }
        require(iterations in 1..MAX_ITERATIONS) { "iterations out of range: $iterations" }
        if (file.exists() && !overwrite) {
            throw UnlockFailed("${file.path} already exists — pass overwrite to replace it")
        }
        file.parentFile?.let { dir ->
            if (!dir.isDirectory && dir.mkdirs()) restrictToOwner(dir)
        }

        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val envelope = seal(secret, passphrase, salt, iv, iterations)

        val temp = File(file.parentFile, "${file.name}.tmp")
        temp.createNewFile()
        // Restrict *before* the first byte is written: a fresh file is at the
        // umask default, and a world-readable ciphertext window is exactly the
        // window that matters.
        restrictToOwner(temp)
        temp.writeBytes(envelope)
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
    }

    /** The encryption half, over explicit salt/IV — what [write] and the vector test use. */
    internal fun seal(secret: ByteArray, passphrase: CharArray, salt: ByteArray, iv: ByteArray, iterations: Int): ByteArray {
        require(salt.size == SALT_BYTES && iv.size == IV_BYTES)
        val header = header(salt, iv, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        return header + cipher.doFinal(secret)
    }

    // ------------------------------------------------------------------- read

    /** Decrypts [file] under [passphrase]; every failure surfaces as [UnlockFailed]. */
    fun readSecret(file: File, passphrase: CharArray): ByteArray {
        if (!file.isFile) throw UnlockFailed("no key file at ${file.path}")
        val bytes = try {
            file.readBytes()
        } catch (e: IOException) {
            throw UnlockFailed("cannot read ${file.path}: ${e.message}")
        }
        return unseal(bytes, passphrase, file.path)
    }

    /** The decrypt half, over bytes already in hand — what [readSecret] and the tests use. */
    internal fun unseal(bytes: ByteArray, passphrase: CharArray, label: String = "key file"): ByteArray {
        val headerBytes = MAGIC.length + 1 + 4 + SALT_BYTES + IV_BYTES
        if (bytes.size <= headerBytes) throw UnlockFailed("$label is too short to be a key file")
        if (String(bytes, 0, MAGIC.length, Charsets.US_ASCII) != MAGIC) {
            throw UnlockFailed("$label is not a monero-verifier key file")
        }
        val version = bytes[MAGIC.length]
        if (version != VERSION) throw UnlockFailed("$label is format version $version, this build reads $VERSION")

        val iterations = DataInputStream(bytes.inputStream()).use { stream ->
            stream.skip((MAGIC.length + 1).toLong())
            stream.readInt()
        }
        if (iterations < 1 || iterations > MAX_ITERATIONS) {
            throw UnlockFailed("$label declares an implausible iteration count ($iterations)")
        }
        val saltStart = MAGIC.length + 1 + 4
        val salt = bytes.copyOfRange(saltStart, saltStart + SALT_BYTES)
        val iv = bytes.copyOfRange(saltStart + SALT_BYTES, headerBytes)
        val header = bytes.copyOfRange(0, headerBytes)
        val ciphertext = bytes.copyOfRange(headerBytes, bytes.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt, iterations), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(header)
        val plaintext = try {
            cipher.doFinal(ciphertext)
        } catch (e: javax.crypto.AEADBadTagException) {
            throw UnlockFailed("wrong passphrase, or $label has been modified")
        }
        if (plaintext.size != SECRET_BYTES) {
            throw UnlockFailed("$label holds a ${plaintext.size}-byte secret, expected $SECRET_BYTES")
        }
        return plaintext
    }

    // --------------------------------------------------------------- internals

    private fun header(salt: ByteArray, iv: ByteArray, iterations: Int): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        DataOutputStream(buffer).run {
            write(MAGIC.toByteArray(Charsets.US_ASCII))
            write(VERSION.toInt())
            writeInt(iterations)
            write(salt)
            write(iv)
            flush()
        }
        return buffer.toByteArray()
    }

    private fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(passphrase, salt, iterations, KEY_BITS)
        try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512")
            return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
        } finally {
            spec.clearPassword()
        }
    }

    /** `chmod 600` (directories `700`) where the platform supports it; a no-op elsewhere. */
    private fun restrictToOwner(file: File) {
        runCatching {
            val perms = java.nio.file.attribute.PosixFilePermissions.fromString(
                if (file.isDirectory) "rwx------" else "rw-------",
            )
            java.nio.file.Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }
}
