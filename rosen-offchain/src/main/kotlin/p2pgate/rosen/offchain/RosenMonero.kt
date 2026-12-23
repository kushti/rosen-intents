package p2pgate.rosen.offchain

import p2pgate.dealprotocol.Blake2b256
import p2pgate.monero.AddressKind
import p2pgate.monero.MoneroAddress
import p2pgate.monero.MoneroAddressInfo

/** Creates Monero address commitments bound to deal fields, vault nonces, and amounts. */
object RosenMonero {
    val ADDRESS_DOMAIN = "RosenXmrAddressV1".encodeToByteArray()

    enum class AddressField(val tag: Int) {
        SOURCE(0),
        SERVICE_DEPOSIT(1),
        RECEIVING(2),
    }

    fun addressCommitment(
        address: MoneroAddressInfo,
        field: AddressField,
        vaultId: ByteArray,
        nonce: Long,
        expectedAmount: Long,
    ): ByteArray {
        require(address.kind != AddressKind.INTEGRATED && address.bytes.size == MoneroAddress.STANDARD_SIZE) {
            "only standard and subaddress Monero addresses are supported"
        }
        vaultId.requireSize(32, "vaultId")
        require(nonce >= 0 && expectedAmount > 0) { "invalid Monero address binding" }
        return Blake2b256.digest(
            ADDRESS_DOMAIN,
            byteArrayOf(field.tag.toByte()),
            vaultId,
            longBytes(nonce),
            address.bytes,
            longBytes(expectedAmount),
        )
    }
}
