package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.ChaCha20ParameterSpec
import javax.crypto.spec.SecretKeySpec
import p2pgate.rosen.offchain.unsigned32

/** Implements NIP-44 version 2 authenticated encryption and decryption. */
object Nip44 {
    private const val VERSION = 2
    private const val MAX_PLAINTEXT = 128 * 1024
    private val random = SecureRandom()

    fun encrypt(plaintext: ByteArray, senderSecret: BigInteger, recipientPubkey: ByteArray, nonce: ByteArray = ByteArray(32).also(random::nextBytes)): String {
        require(plaintext.isNotEmpty() && plaintext.size <= MAX_PLAINTEXT) { "invalid NIP44 plaintext size" }
        require(nonce.size == 32) { "NIP44 nonce must be 32 bytes" }
        val conversation = conversationKey(senderSecret, recipientPubkey)
        val keys = messageKeys(conversation, nonce)
        val cipher = Cipher.getInstance("ChaCha20")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.copyOfRange(0, 32), "ChaCha20"), ChaCha20ParameterSpec(keys.copyOfRange(32, 44), 0))
        val ciphertext = cipher.doFinal(pad(plaintext))
        val mac = hmac(keys.copyOfRange(44, 76), nonce + ciphertext)
        return Base64.getEncoder().encodeToString(byteArrayOf(VERSION.toByte()) + nonce + ciphertext + mac)
    }

    fun encrypt(text: String, senderSecret: BigInteger, recipientPubkey: ByteArray): String =
        encrypt(text.encodeToByteArray(), senderSecret, recipientPubkey)

    fun decrypt(payload: String, recipientSecret: BigInteger, senderPubkey: ByteArray): ByteArray {
        require(payload.length >= 132) { "NIP44 payload is too short" }
        val raw = Base64.getDecoder().decode(payload)
        require(raw.size >= 99 && raw[0].toInt() == VERSION) { "unsupported NIP44 payload" }
        val nonce = raw.copyOfRange(1, 33)
        val ciphertext = raw.copyOfRange(33, raw.size - 32)
        val expectedMac = raw.copyOfRange(raw.size - 32, raw.size)
        val conversation = conversationKey(recipientSecret, senderPubkey)
        val keys = messageKeys(conversation, nonce)
        val actualMac = hmac(keys.copyOfRange(44, 76), nonce + ciphertext)
        require(MessageDigest.isEqual(expectedMac, actualMac)) { "NIP44 authentication failed" }
        val cipher = Cipher.getInstance("ChaCha20")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.copyOfRange(0, 32), "ChaCha20"), ChaCha20ParameterSpec(keys.copyOfRange(32, 44), 0))
        return unpad(cipher.doFinal(ciphertext))
    }

    fun decryptToString(payload: String, recipientSecret: BigInteger, senderPubkey: ByteArray): String =
        decrypt(payload, recipientSecret, senderPubkey).decodeToString()

    internal fun conversationKey(secret: BigInteger, peerPubkey: ByteArray): ByteArray {
        val shared = Bip340.liftX(peerPubkey).multiply(secret).normalize()
        require(!shared.isInfinity) { "invalid ECDH result" }
        return hmac("nip44-v2".encodeToByteArray(), shared.affineXCoord.toBigInteger().toByteArray().unsigned32())
    }

    private fun messageKeys(conversationKey: ByteArray, nonce: ByteArray): ByteArray = hkdfExpand(conversationKey, nonce, 76)

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        var previous = ByteArray(0)
        val output = ByteArray(length)
        var offset = 0
        var counter = 1
        while (offset < length) {
            previous = hmac(prk, previous + info + byteArrayOf(counter.toByte()))
            val count = minOf(previous.size, length - offset)
            previous.copyInto(output, offset, 0, count)
            offset += count
            counter++
        }
        return output
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    internal fun paddedLength(length: Int): Int {
        require(length > 0 && length <= MAX_PLAINTEXT)
        if (length <= 32) return 32
        val nextPower = 1 shl (32 - Integer.numberOfLeadingZeros(length - 1))
        if (length < 65536) return nextPower
        val chunk = nextPower / 8
        if (length % chunk == 0) return length
        return chunk * (length / chunk + 1)
    }

    private fun pad(plaintext: ByteArray): ByteArray {
        val padded = paddedLength(plaintext.size)
        val prefixSize = if (plaintext.size < 65536) 2 else 6
        val out = ByteArray(prefixSize + padded)
        if (prefixSize == 2) {
            out[0] = (plaintext.size ushr 8).toByte()
            out[1] = plaintext.size.toByte()
        } else {
            out[2] = (plaintext.size ushr 24).toByte()
            out[3] = (plaintext.size ushr 16).toByte()
            out[4] = (plaintext.size ushr 8).toByte()
            out[5] = plaintext.size.toByte()
        }
        plaintext.copyInto(out, prefixSize)
        return out
    }

    private fun unpad(padded: ByteArray): ByteArray {
        require(padded.size >= 34) { "invalid NIP44 padding" }
        val prefixSize = if (padded[0] == 0.toByte() && padded[1] == 0.toByte()) 6 else 2
        val length = if (prefixSize == 2) {
            (padded[0].toInt() and 0xff) shl 8 or (padded[1].toInt() and 0xff)
        } else {
            require(padded.size >= 40) { "invalid extended NIP44 padding" }
            (padded[2].toInt() and 0xff) shl 24 or (padded[3].toInt() and 0xff) shl 16 or
                (padded[4].toInt() and 0xff) shl 8 or (padded[5].toInt() and 0xff)
        }
        require(length in 1..MAX_PLAINTEXT && prefixSize + paddedLength(length) == padded.size) { "invalid NIP44 plaintext length" }
        require(padded.copyOfRange(prefixSize + length, padded.size).all { it == 0.toByte() }) { "nonzero NIP44 padding" }
        return padded.copyOfRange(prefixSize, prefixSize + length)
    }
}
