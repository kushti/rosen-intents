package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.math.ec.ECPoint
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.unsigned32

/** Implements BIP-340 x-only secp256k1 public keys, signatures, and verification. */
object Bip340 {
    private val params = SECNamedCurves.getByName("secp256k1")
    private val n = params.n
    private val p = params.curve.field.characteristic
    private val random = SecureRandom()

    fun publicKey(secret: BigInteger): ByteArray {
        requireSecret(secret)
        return x32(params.g.multiply(secret).normalize())
    }

    fun sign(secret: BigInteger, message: ByteArray, auxRand: ByteArray = ByteArray(32).also(random::nextBytes)): ByteArray {
        requireSecret(secret)
        require(message.size == 32) { "BIP340 signs a 32-byte message" }
        require(auxRand.size == 32) { "auxiliary randomness must be 32 bytes" }
        val point = params.g.multiply(secret).normalize()
        val d = if (point.affineYCoord.toBigInteger().testBit(0)) n.subtract(secret) else secret
        val px = x32(point)
        val t = xor(d.toByteArray().unsigned32(), taggedHash("BIP0340/aux", auxRand))
        val nonceHash = taggedHash("BIP0340/nonce", t, px, message)
        val k0 = BigInteger(1, nonceHash).mod(n)
        require(k0.signum() != 0) { "derived zero nonce" }
        val rPoint = params.g.multiply(k0).normalize()
        val k = if (rPoint.affineYCoord.toBigInteger().testBit(0)) n.subtract(k0) else k0
        val rx = x32(rPoint)
        val e = BigInteger(1, taggedHash("BIP0340/challenge", rx, px, message)).mod(n)
        val s = k.add(e.multiply(d)).mod(n).toByteArray().unsigned32()
        return rx + s
    }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || message.size != 32 || signature.size != 64) return false
        return runCatching {
            val r = BigInteger(1, signature.copyOfRange(0, 32))
            val s = BigInteger(1, signature.copyOfRange(32, 64))
            if (r >= p || s >= n) return false
            val point = liftX(publicKey)
            val e = BigInteger(1, taggedHash("BIP0340/challenge", signature.copyOfRange(0, 32), publicKey, message)).mod(n)
            val rPoint = params.g.multiply(s).subtract(point.multiply(e)).normalize()
            !rPoint.isInfinity && !rPoint.affineYCoord.toBigInteger().testBit(0) && x32(rPoint).contentEquals(signature.copyOfRange(0, 32))
        }.getOrDefault(false)
    }

    internal fun liftX(xBytes: ByteArray): ECPoint {
        require(xBytes.size == 32) { "x-only public key must be 32 bytes" }
        val x = BigInteger(1, xBytes)
        require(x < p) { "public key x coordinate is out of range" }
        val exponent = p.add(BigInteger.ONE).shiftRight(2)
        val y = x.modPow(BigInteger.valueOf(3), p).add(BigInteger.valueOf(7)).mod(p).modPow(exponent, p)
        check(y.multiply(y).mod(p) == x.modPow(BigInteger.valueOf(3), p).add(BigInteger.valueOf(7)).mod(p)) { "public key is not on secp256k1" }
        val evenY = if (y.testBit(0)) p.subtract(y) else y
        return params.curve.createPoint(x, evenY)
    }

    internal fun taggedHash(tag: String, vararg inputs: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val tagHash = digest.digest(tag.toByteArray(Charsets.UTF_8))
        digest.update(tagHash)
        digest.update(tagHash)
        inputs.forEach(digest::update)
        return digest.digest()
    }

    private fun x32(point: ECPoint): ByteArray = point.affineXCoord.toBigInteger().toByteArray().unsigned32()
    private fun xor(a: ByteArray, b: ByteArray): ByteArray = ByteArray(32) { (a[it].toInt() xor b[it].toInt()).toByte() }
    private fun requireSecret(secret: BigInteger) = require(secret.signum() > 0 && secret < n) { "invalid secp256k1 secret" }
}
