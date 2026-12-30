package p2pgate.monero.verifier

import java.math.BigInteger
import p2pgate.monero.AddressKind
import p2pgate.monero.Keccak256
import p2pgate.monero.MoneroAddressInfo
import p2pgate.monero.MoneroBase58

/**
 * The outputs of one transaction that a tx proof shows to pay an address.
 *
 * [keys] are the one-time output keys, lowercase hex, in output order, and
 * never empty. [byPayer] is true for an `OutProofV2`, which only someone who
 * knows the transaction secret key can make, and false for an `InProofV2`,
 * which the receiver makes with the private view key.
 */
class PaidOutputs(val byPayer: Boolean, val keys: List<String>)

/** Finds the outputs a tx proof pays to an address; null when the proof shows none. */
fun interface PaidOutputFinder {
    fun find(tx: DaemonTx, address: MoneroAddressInfo, message: String, proof: String): PaidOutputs?
}

/**
 * Reads the paid outputs out of a Monero tx proof, the way `wallet2::check_tx_proof`
 * finds them (`specs/monero-implementation.md` §4.2.1).
 *
 * A proof carries one shared secret and one signature for the transaction
 * public key and for each additional one. A signature is checked here, as
 * `crypto_ops::check_tx_proof` version 2 checks it; a shared secret whose
 * signature does not hold is not used. Output `n` pays the address when its
 * key equals `Hs(8·S ‖ n)·G + B`, with `S` a checked shared secret and `B` the
 * address spend key, and its view tag, if it has one, agrees.
 *
 * Every input here is public, so nothing needs to run in constant time. This
 * code is stricter than the wallet where the two could differ: it refuses
 * encodings that are not canonical and `extra` fields it does not know. A
 * proof the wallet accepts and this code cannot read pays nothing.
 */
object TxProofOutputs : PaidOutputFinder {
    private const val OUT_HEADER = "OutProofV2"
    private const val IN_HEADER = "InProofV2"
    private const val SECRET_CHARS = 44
    private const val SIGNATURE_CHARS = 88
    private const val MAX_RECORDS = 64
    private val SEPARATOR = Keccak256.digest("TXPROOF_V2".toByteArray(Charsets.US_ASCII))
    private val VIEW_TAG_SALT = "view_tag".toByteArray(Charsets.US_ASCII)
    private val EIGHT = BigInteger.valueOf(8)
    private val ZERO_DERIVATION = ByteArray(32)

    private class Record(val secret: ByteArray, val signature: ByteArray)

    override fun find(tx: DaemonTx, address: MoneroAddressInfo, message: String, proof: String): PaidOutputs? {
        if (address.kind == AddressKind.INTEGRATED) return null
        val byPayer = when {
            proof.startsWith(OUT_HEADER) -> true
            proof.startsWith(IN_HEADER) -> false
            else -> return null
        }
        val records = parseRecords(proof.substring(if (byPayer) OUT_HEADER.length else IN_HEADER.length)) ?: return null
        val txKeys = parseExtra(tx.extra) ?: return null
        if (records.size != txKeys.size) return null
        if (tx.viewTags.size != tx.outputKeys.size) return null
        val txid = runCatching { hexToBytes(tx.txHash) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        val spend = address.bytes.copyOfRange(1, 33)
        val view = address.bytes.copyOfRange(33, 65)
        val spendPoint = Ed25519.decode(spend) ?: return null
        val subaddressSpend = if (address.kind == AddressKind.SUBADDRESS) spend else null
        val prefixHash = Keccak256.digest(txid + message.toByteArray(Charsets.UTF_8))

        // derivations[0] belongs to the transaction public key, derivations[i + 1] to additional key i.
        // A record whose signature does not hold gives no derivation.
        val derivations = records.mapIndexed { index, record ->
            val good = if (byPayer) {
                signatureHolds(prefixHash, txKeys[index], view, subaddressSpend, record.secret, record.signature)
            } else {
                signatureHolds(prefixHash, view, txKeys[index], subaddressSpend, record.secret, record.signature)
            }
            if (!good) return@mapIndexed null
            Ed25519.decode(record.secret)?.let { Ed25519.encode(Ed25519.multiply(EIGHT, it)) }
        }
        if (derivations.all { it == null }) return null

        // wallet2 leaves the derivation of a failed additional record at zero and still tries it on the outputs,
        // so its amount can count an output made for the all-zero derivation. No payment has such an
        // output, the receiver's wallet does not find it, and this code would not see it: a
        // transaction with one is refused whole, so that the wallet's amount and the outputs found
        // here cannot differ that way.
        if (tx.outputKeys.withIndex().any { (n, key) -> oneTimeKey(ZERO_DERIVATION, n, spendPoint) == key.lowercase() }) return null

        val paid = tx.outputKeys.filterIndexed { n, key ->
            val index = varint(n)
            val candidates = listOf(derivations[0], if (derivations.size > 1) derivations.getOrNull(n + 1) else null)
            candidates.filterNotNull().any { derivation ->
                val tag = tx.viewTags[n]
                if (tag != null && (Keccak256.digest(VIEW_TAG_SALT + derivation + index)[0].toInt() and 0xff) != tag) return@any false
                oneTimeKey(derivation, n, spendPoint) == key.lowercase()
            }
        }.map { it.lowercase() }
        return if (paid.isEmpty()) null else PaidOutputs(byPayer, paid)
    }

    /** `crypto_ops::check_tx_proof`, version 2: `X = c·R + r·(B or G)`, `Y = c·D + r·A`, `c == Hs(msg ‖ D ‖ X ‖ Y ‖ sep ‖ R ‖ A ‖ B)`. */
    private fun signatureHolds(prefixHash: ByteArray, r: ByteArray, a: ByteArray, b: ByteArray?, d: ByteArray, signature: ByteArray): Boolean {
        val rPoint = Ed25519.decode(r) ?: return false
        val aPoint = Ed25519.decode(a) ?: return false
        val dPoint = Ed25519.decode(d) ?: return false
        val base = if (b == null) Ed25519.G else Ed25519.decode(b) ?: return false
        val c = Ed25519.littleEndian(signature.copyOfRange(0, 32))
        val response = Ed25519.littleEndian(signature.copyOfRange(32, 64))
        if (c >= Ed25519.L || response >= Ed25519.L) return false
        val x = Ed25519.add(Ed25519.multiply(c, rPoint), Ed25519.multiply(response, base))
        val y = Ed25519.add(Ed25519.multiply(c, dPoint), Ed25519.multiply(response, aPoint))
        val challenge = hashToScalar(prefixHash + d + Ed25519.encode(x) + Ed25519.encode(y) + SEPARATOR + r + a + (b ?: ByteArray(32)))
        return challenge == c
    }

    private fun parseRecords(body: String): List<Record>? {
        val size = SECRET_CHARS + SIGNATURE_CHARS
        if (body.isEmpty() || body.length % size != 0 || body.length / size > MAX_RECORDS) return null
        return (0 until body.length / size).map { i ->
            val offset = i * size
            val secret = runCatching { MoneroBase58.decode(body.substring(offset, offset + SECRET_CHARS)) }.getOrNull()
            val signature = runCatching { MoneroBase58.decode(body.substring(offset + SECRET_CHARS, offset + size)) }.getOrNull()
            if (secret == null || signature == null || secret.size != 32 || signature.size != 64) return null
            Record(secret, signature)
        }
    }

    /**
     * The transaction public key followed by the additional ones, from `extra`.
     * Only the fields a wallet writes are read: public key (01), nonce (02) and
     * additional public keys (04). As in the wallet, the first public key field
     * is the transaction public key. Anything else is refused.
     */
    internal fun parseExtra(extra: ByteArray): List<ByteArray>? {
        var i = 0
        var txKey: ByteArray? = null
        var additional: List<ByteArray>? = null
        while (i < extra.size) {
            when (extra[i++].toInt() and 0xff) {
                1 -> {
                    if (i + 32 > extra.size) return null
                    if (txKey == null) txKey = extra.copyOfRange(i, i + 32)
                    i += 32
                }
                2 -> {
                    if (i >= extra.size) return null
                    val length = extra[i++].toInt() and 0xff
                    if (length >= 0x80 || i + length > extra.size) return null
                    i += length
                }
                4 -> {
                    if (i >= extra.size || additional != null) return null
                    val count = extra[i++].toInt() and 0xff
                    if (count >= 0x80 || i + 32 * count > extra.size) return null
                    additional = (0 until count).map { extra.copyOfRange(i + 32 * it, i + 32 * it + 32) }
                    i += 32 * count
                }
                else -> return null
            }
        }
        return listOf(txKey ?: return null) + additional.orEmpty()
    }

    /** The key of output [n] for an address with spend key [spendPoint] under [derivation]: `Hs(derivation ‖ n)·G + B`, lowercase hex. */
    internal fun oneTimeKey(derivation: ByteArray, n: Int, spendPoint: Ed25519.Point): String =
        Ed25519.encode(Ed25519.add(Ed25519.multiply(hashToScalar(derivation + varint(n)), Ed25519.G), spendPoint)).toHex()

    private fun hashToScalar(data: ByteArray): BigInteger = Ed25519.littleEndian(Keccak256.digest(data)).mod(Ed25519.L)

    private fun varint(value: Int): ByteArray {
        val out = ArrayList<Byte>()
        var rest = value
        while (rest >= 0x80) {
            out.add(((rest and 0x7f) or 0x80).toByte())
            rest = rest ushr 7
        }
        out.add(rest.toByte())
        return out.toByteArray()
    }
}

/**
 * Just enough Ed25519 group arithmetic to check a tx proof: decoding, encoding,
 * addition and scalar multiplication, on extended coordinates with the complete
 * addition law. Not constant time; for public values only.
 */
internal object Ed25519 {
    val P: BigInteger = BigInteger.valueOf(2).pow(255) - BigInteger.valueOf(19)
    val L: BigInteger = BigInteger.valueOf(2).pow(252) + BigInteger("27742317777372353535851937790883648493")
    private val D: BigInteger = (BigInteger.valueOf(-121665) * BigInteger.valueOf(121666).modInverse(P)).mod(P)
    private val TWO_D: BigInteger = (D + D).mod(P)
    private val SQRT_MINUS_ONE: BigInteger = BigInteger.valueOf(2).modPow((P - BigInteger.ONE) / BigInteger.valueOf(4), P)

    class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    val IDENTITY = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    val G: Point = decode(hexToBytes("5866666666666666666666666666666666666666666666666666666666666666"))!!

    fun littleEndian(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    /** The point with this canonical 32-byte encoding, or null. */
    fun decode(bytes: ByteArray): Point? {
        if (bytes.size != 32) return null
        val raw = littleEndian(bytes)
        val sign = raw.testBit(255)
        val y = raw.clearBit(255)
        if (y >= P) return null
        val yy = (y * y).mod(P)
        val u = (yy - BigInteger.ONE).mod(P)
        val v = (D * yy + BigInteger.ONE).mod(P)
        // x = u·v³·(u·v⁷)^((p-5)/8), then fixed up by sqrt(-1) if needed.
        var x = (u * v.modPow(BigInteger.valueOf(3), P) * (u * v.modPow(BigInteger.valueOf(7), P)).modPow((P - BigInteger.valueOf(5)) / BigInteger.valueOf(8), P)).mod(P)
        val vxx = (v * x * x).mod(P)
        if (vxx != u) {
            if (vxx != (P - u).mod(P)) return null
            x = (x * SQRT_MINUS_ONE).mod(P)
        }
        if (x.signum() == 0 && sign) return null
        if (x.testBit(0) != sign) x = P - x
        return Point(x, y, BigInteger.ONE, (x * y).mod(P))
    }

    fun encode(point: Point): ByteArray {
        val inverse = point.z.modInverse(P)
        val x = (point.x * inverse).mod(P)
        var y = (point.y * inverse).mod(P)
        if (x.testBit(0)) y = y.setBit(255)
        val bigEndian = y.toByteArray()
        val out = ByteArray(32)
        for (i in 0 until minOf(32, bigEndian.size)) out[i] = bigEndian[bigEndian.size - 1 - i]
        return out
    }

    fun add(a: Point, b: Point): Point {
        val aa = ((a.y - a.x) * (b.y - b.x)).mod(P)
        val bb = ((a.y + a.x) * (b.y + b.x)).mod(P)
        val cc = (a.t * TWO_D * b.t).mod(P)
        val dd = (a.z * BigInteger.valueOf(2) * b.z).mod(P)
        val e = bb - aa
        val f = dd - cc
        val g = dd + cc
        val h = bb + aa
        return Point((e * f).mod(P), (g * h).mod(P), (f * g).mod(P), (e * h).mod(P))
    }

    fun multiply(scalar: BigInteger, point: Point): Point {
        require(scalar.signum() >= 0) { "negative scalar" }
        var result = IDENTITY
        var addend = point
        for (bit in 0 until scalar.bitLength()) {
            if (scalar.testBit(bit)) result = add(result, addend)
            addend = add(addend, addend)
        }
        return result
    }
}
