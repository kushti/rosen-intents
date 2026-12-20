package p2pgate.monero

import org.bouncycastle.crypto.digests.KeccakDigest

/**
 * Keccak-256 (`specs/monero-implementation.md` §2.1) via BouncyCastle. Keccak-256
 * is NOT SHA3-256 — never substitute `MessageDigest.getInstance("SHA3-256")`.
 */
object Keccak256 {
    fun digest(data: ByteArray): ByteArray {
        val digest = KeccakDigest(256)
        digest.update(data, 0, data.size)
        val out = ByteArray(32)
        digest.doFinal(out, 0)
        return out
    }
}
