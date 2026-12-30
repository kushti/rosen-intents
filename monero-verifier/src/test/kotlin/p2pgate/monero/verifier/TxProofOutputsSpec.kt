package p2pgate.monero.verifier

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.monero.AddressKind
import p2pgate.monero.MoneroAddressInfo
import p2pgate.monero.Network

/** [TxProofOutputs]: which outputs of a transaction a tx proof pays to an address. */
class TxProofOutputsSpec {
    private class Case(line: String) {
        private val fields = line.split("|")
        val name = fields[0]
        val keys = fields[6].split(",")
        val tx = DaemonTx(fields[1], 100, false, 0uL, keys, fields[7].split(",").map { if (it.isEmpty()) null else it.toInt(16) }, hexToBytes(fields[5]))
        val address = hexToBytes(fields[2]).let { raw ->
            val subaddress = (raw[0].toInt() and 0xff) in setOf(36, 42, 63)
            MoneroAddressInfo(Network.TESTNET, if (subaddress) AddressKind.SUBADDRESS else AddressKind.STANDARD, raw)
        }
        val message = fields[3]
        val proof = fields[4]
        val expected = fields[8]

        init {
            require(fields.size == 9) { "malformed vector $name" }
        }
    }

    private val cases = checkNotNull(javaClass.getResource("/tx-proof-vectors.txt")) { "vectors are missing" }
        .readText().lines().filter { it.isNotBlank() && !it.startsWith("#") }.map { Case(it) }

    @Test
    fun `the outputs a proof pays are found as the wallet finds them`() {
        assertEquals(31, cases.size)
        assertEquals(12, cases.count { it.expected != "none" })
        assertEquals(6, cases.count { it.name.startsWith("testnet ") })
        cases.forEach { case ->
            val paid = TxProofOutputs.find(case.tx, case.address, case.message, case.proof)
            val found = if (paid == null) {
                "none"
            } else {
                (if (paid.byPayer) "out:" else "in:") + paid.keys.joinToString(",") { case.keys.indexOf(it).toString() }
            }
            assertEquals(case.expected, found, case.name)
        }
    }

    @Test
    fun `a proof it cannot read pays nothing`() {
        val case = cases.first { it.expected.startsWith("out:") }
        assertNotNull(TxProofOutputs.find(case.tx, case.address, case.message, case.proof))
        listOf(
            "",
            "OutProofV2",
            "OutProofV1" + case.proof.removePrefix("OutProofV2"),
            "ReserveProofV2" + case.proof.removePrefix("OutProofV2"),
            case.proof + "1",
            case.proof.dropLast(1),
            case.proof + case.proof.removePrefix("OutProofV2"),
            case.proof.replaceRange(20, 21, "0"),
        ).forEach { proof -> assertNull(TxProofOutputs.find(case.tx, case.address, case.message, proof), proof) }

        val integrated = MoneroAddressInfo(Network.TESTNET, AddressKind.INTEGRATED, case.address.bytes)
        assertNull(TxProofOutputs.find(case.tx, integrated, case.message, case.proof))
        val noTags = DaemonTx(case.tx.txHash, 100, false, 0uL, case.tx.outputKeys, emptyList(), case.tx.extra)
        assertNull(TxProofOutputs.find(noTags, case.address, case.message, case.proof))
        val noExtra = DaemonTx(case.tx.txHash, 100, false, 0uL, case.tx.outputKeys, case.tx.viewTags)
        assertNull(TxProofOutputs.find(noExtra, case.address, case.message, case.proof))
    }

    @Test
    fun `a transaction with an output made for the zero derivation is refused`() {
        val case = cases.first { it.expected.startsWith("out:") }
        val spend = Ed25519.decode(case.address.bytes.copyOfRange(1, 33))!!
        fun with(third: String) = DaemonTx(case.tx.txHash, 100, false, 0uL, case.tx.outputKeys + third, case.tx.viewTags + null, case.tx.extra)
        // A third output that is nobody's leaves the payment as it was.
        val other = Ed25519.encode(Ed25519.multiply(BigInteger.valueOf(5), Ed25519.G)).toHex()
        assertEquals(TxProofOutputs.find(case.tx, case.address, case.message, case.proof)!!.keys, TxProofOutputs.find(with(other), case.address, case.message, case.proof)!!.keys)
        // The wallet would add the amount of an output built on the all-zero derivation; here the whole transaction is refused.
        val zero = TxProofOutputs.oneTimeKey(ByteArray(32), 2, spend)
        assertNull(TxProofOutputs.find(with(zero), case.address, case.message, case.proof))
        // The index is part of the key: the output for index 1, placed third, is nobody's.
        assertNotNull(TxProofOutputs.find(with(TxProofOutputs.oneTimeKey(ByteArray(32), 1, spend)), case.address, case.message, case.proof))
    }

    @Test
    fun `only the extra fields a wallet writes are read`() {
        val key = ByteArray(32) { 7 }
        val second = ByteArray(32) { 8 }
        assertEquals(listOf(key.toList()), TxProofOutputs.parseExtra(byteArrayOf(1) + key)?.map { it.toList() })
        // Nonce before the key, then two additional keys; a second public key field is not the transaction key.
        val full = byteArrayOf(2, 2, 9, 9, 1) + key + byteArrayOf(1) + second + byteArrayOf(4, 2) + second + key
        assertEquals(listOf(key.toList(), second.toList(), key.toList()), TxProofOutputs.parseExtra(full)?.map { it.toList() })
        listOf(
            ByteArray(0),
            byteArrayOf(2, 1, 0),
            byteArrayOf(1) + key.copyOf(31),
            byteArrayOf(1) + key + byteArrayOf(2, 5, 0),
            byteArrayOf(1) + key + byteArrayOf(4, 1) + key.copyOf(31),
            byteArrayOf(1) + key + byteArrayOf(4, 1) + key + byteArrayOf(4, 1) + key,
            byteArrayOf(1) + key + byteArrayOf(3, 0),
            byteArrayOf(1) + key + byteArrayOf(0),
            byteArrayOf(1) + key + byteArrayOf(2),
        ).forEach { extra -> assertNull(TxProofOutputs.parseExtra(extra), extra.toHex()) }
    }

    @Test
    fun `curve arithmetic holds its basic identities`() {
        val identity = Ed25519.encode(Ed25519.IDENTITY)
        assertEquals("01" + "00".repeat(31), identity.toHex())
        assertEquals(identity.toHex(), Ed25519.encode(Ed25519.multiply(Ed25519.L, Ed25519.G)).toHex())
        val seven = Ed25519.multiply(BigInteger.valueOf(7), Ed25519.G)
        val sum = Ed25519.add(Ed25519.multiply(BigInteger.valueOf(3), Ed25519.G), Ed25519.multiply(BigInteger.valueOf(4), Ed25519.G))
        assertEquals(Ed25519.encode(seven).toHex(), Ed25519.encode(sum).toHex())
        assertEquals(Ed25519.encode(seven).toHex(), Ed25519.encode(Ed25519.decode(Ed25519.encode(seven))!!).toHex())
        // Not on the curve, and encodings that are not canonical: y = p, and x = 0 with the sign bit set.
        assertNull(Ed25519.decode(hexToBytes("02" + "00".repeat(31))))
        assertNull(Ed25519.decode(hexToBytes("ed" + "ff".repeat(30) + "7f")))
        assertNull(Ed25519.decode(hexToBytes("01" + "00".repeat(30) + "80")))
        assertNull(Ed25519.decode(ByteArray(31)))
        assertTrue(Ed25519.L.isProbablePrime(40))
    }
}
