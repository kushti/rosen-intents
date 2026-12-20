package p2pgate.monero

enum class Network(val eventCode: Int) {
    MAINNET(0),
    STAGENET(1),
    TESTNET(2),
}

enum class AddressKind {
    STANDARD,
    SUBADDRESS,
    INTEGRATED,
}

class MoneroAddressInfo(
    val network: Network,
    val kind: AddressKind,
    val bytes: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is MoneroAddressInfo &&
            network == other.network &&
            kind == other.kind &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int {
        var result = network.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + bytes.contentHashCode()
        return result
    }

    override fun toString(): String = "MoneroAddressInfo(network=$network, kind=$kind)"
}

/**
 * Monero address decoding (`specs/monero-implementation.md` §2.1). The returned
 * [MoneroAddressInfo.bytes] are the full 69 (or 77) bytes, including the
 * network prefix and the Keccak-256 checksum — the hash commits to the
 * network and checksum, not just the two public keys. Integrated addresses
 * decode (for negative tests) but are rejected by [Hashes].
 */
object MoneroAddress {

    const val STANDARD_SIZE = 69
    const val INTEGRATED_SIZE = 77
    private const val CHECKSUM_SIZE = 4

    /** Network prefix tags (`cryptonote_config.h`); all below 128, so one encoded byte. */
    private val PREFIXES = mapOf(
        18 to (Network.MAINNET to AddressKind.STANDARD),
        19 to (Network.MAINNET to AddressKind.INTEGRATED),
        42 to (Network.MAINNET to AddressKind.SUBADDRESS),
        53 to (Network.TESTNET to AddressKind.STANDARD),
        54 to (Network.TESTNET to AddressKind.INTEGRATED),
        63 to (Network.TESTNET to AddressKind.SUBADDRESS),
        24 to (Network.STAGENET to AddressKind.STANDARD),
        25 to (Network.STAGENET to AddressKind.INTEGRATED),
        36 to (Network.STAGENET to AddressKind.SUBADDRESS),
    )

    fun decodeAddress(s: String): MoneroAddressInfo {
        val raw = MoneroBase58.decode(s)
        require(raw.size == STANDARD_SIZE || raw.size == INTEGRATED_SIZE) {
            "bad address length ${raw.size} (expected $STANDARD_SIZE or $INTEGRATED_SIZE)"
        }
        val tag = raw[0].toInt() and 0xff
        require(tag and 0x80 == 0) { "multi-byte varint prefix is not supported" }
        val (network, kind) = PREFIXES[tag]
            ?: throw IllegalArgumentException("unknown address prefix $tag")
        val expected = if (kind == AddressKind.INTEGRATED) INTEGRATED_SIZE else STANDARD_SIZE
        require(raw.size == expected) { "$kind address must be $expected bytes, got ${raw.size}" }
        val checksum = Keccak256.digest(raw.copyOfRange(0, raw.size - CHECKSUM_SIZE))
        require(
            checksum.copyOfRange(0, CHECKSUM_SIZE)
                .contentEquals(raw.copyOfRange(raw.size - CHECKSUM_SIZE, raw.size))
        ) { "bad address checksum" }
        return MoneroAddressInfo(network, kind, raw)
    }

    fun encodeAddress(info: MoneroAddressInfo): String = MoneroBase58.encode(info.bytes)
}
