package p2pgate.rosen.offchain

import java.math.BigInteger
import java.security.SecureRandom
import org.bouncycastle.asn1.sec.SECNamedCurves
import p2pgate.dealprotocol.Blake2b256

/** Implements Rosen's secp256k1 Schnorr signing, verification, and five-operator quorum checks. */
object RosenSchnorr {
    private val curve = SECNamedCurves.getByName("secp256k1")
    private val order = curve.n
    private val random = SecureRandom()

    fun publicKey(secret: BigInteger): ByteArray {
        requireSecret(secret)
        return curve.g.multiply(secret).normalize().getEncoded(true)
    }

    fun sign(secret: BigInteger, message: ByteArray): ByteArray {
        requireSecret(secret)
        while (true) {
            val nonce = BigInteger(1, ByteArray(32).also(random::nextBytes)).mod(order)
            if (nonce.signum() > 0) {
                val signature = signWithNonce(secret, message, nonce)
                if (BigInteger(1, signature.copyOfRange(33, 65)).signum() > 0) return signature
            }
        }
    }

    internal fun signWithNonce(secret: BigInteger, message: ByteArray, nonce: BigInteger): ByteArray {
        requireSecret(secret)
        require(nonce.signum() > 0 && nonce < order) { "invalid signing nonce" }
        val publicKey = publicKey(secret)
        val r = curve.g.multiply(nonce).normalize().getEncoded(true)
        val e = BigInteger(1, Blake2b256.digest(r, message, publicKey)).mod(order)
        val z = nonce.add(e.multiply(secret)).mod(order)
        return r + z.toByteArray().unsigned32()
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 33 || signature.size != 65) return false
        return runCatching {
            val p = curve.curve.decodePoint(publicKey)
            val r = curve.curve.decodePoint(signature.copyOfRange(0, 33))
            val z = BigInteger(1, signature.copyOfRange(33, 65))
            if (z >= order) return false
            val e = BigInteger(1, Blake2b256.digest(signature.copyOfRange(0, 33), message, publicKey)).mod(order)
            curve.g.multiply(z).normalize() == r.add(p.multiply(e)).normalize()
        }.getOrDefault(false)
    }

    /**
     * Verifies a signature of a confirmed transaction the way the deal contracts do, which accept more than [verify]. They read the nonce
     * point from the first 33 bytes and the response from up to 32 bytes after it, and a point that starts with a zero byte is the identity.
     */
    internal fun verifyConfirmed(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 33 || signature.size < 33) return false
        fun decode(point: ByteArray) = if (point[0] == 0.toByte()) curve.curve.infinity else curve.curve.decodePoint(point)
        return runCatching {
            val nonce = signature.copyOf(33)
            val z = BigInteger(1, signature.copyOfRange(33, minOf(signature.size, 65)))
            val e = BigInteger(1, Blake2b256.digest(nonce, message, publicKey))
            curve.g.multiply(z.mod(order)).normalize() == decode(nonce).add(decode(publicKey).multiply(e.mod(order))).normalize()
        }.getOrDefault(false)
    }

    internal fun verifyQuorum(
        indices: ByteArray,
        signatures: List<ByteArray>,
        keys: List<ByteArray>,
        message: ByteArray,
        verify: (ByteArray, ByteArray, ByteArray) -> Boolean = this::verify,
    ): Boolean {
        if (indices.size != 5 || signatures.size != 5 || (0 until 4).any { indices[it] >= indices[it + 1] }) return false
        return indices.indices.all { i ->
            val index = indices[i].toInt()
            index in keys.indices && verify(keys[index], message, signatures[i])
        }
    }

    private fun requireSecret(secret: BigInteger) {
        require(secret.signum() > 0 && secret < order) { "secret must be in the secp256k1 scalar range" }
    }
}
