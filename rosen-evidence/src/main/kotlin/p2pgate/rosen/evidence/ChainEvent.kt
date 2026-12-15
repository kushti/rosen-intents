package p2pgate.rosen.evidence

import java.nio.ByteBuffer
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

object ChainRecipient {
    private val domain = "RosenChainAddressV1".encodeToByteArray()

    fun commitment(
        chainKey: String,
        wireChainId: Int,
        fieldTag: Int,
        vaultId: ByteArray,
        nonce: Long,
        addressBytes: ByteArray,
        expectedAmount: Long,
    ): ByteArray {
        require(addressBytes.isNotEmpty() && expectedAmount > 0)
        val chain = chainKey.encodeToByteArray()
        return Blake2b256.digest(
            domain, byteArrayOf(chain.size.toByte()), chain,
            ByteBuffer.allocate(4).putInt(wireChainId).array(), byteArrayOf(fieldTag.toByte()),
            vaultId, ByteBuffer.allocate(8).putLong(nonce).array(), addressBytes,
            ByteBuffer.allocate(8).putLong(expectedAmount).array(),
        )
    }
}

object ChainEvent {
    private val domain = "ergo-intent/chain-event/v1".encodeToByteArray()

    fun eventBytes(
        chainKey: String,
        wireChainId: Int,
        network: String,
        recipientCommitment: ByteArray,
        assetId: ByteArray,
        dealId: ByteArray,
        amount: ULong,
        locator: EventLocator,
        inclusionHeight: ULong,
    ): ByteArray {
        require(chainKey.isNotBlank() && network.isNotBlank())
        require(recipientCommitment.size == 32 && assetId.size == 32 && dealId.size == 32)
        val txid = locator.transactionId.hexToBytes()
        require(txid.size == 32 && locator.eventIndex >= 0 && amount > 0uL)
        val chain = chainKey.encodeToByteArray()
        val net = network.encodeToByteArray()
        return domain + byteArrayOf(1, 1) + ByteBuffer.allocate(4).putInt(wireChainId).array() +
            byteArrayOf(chain.size.toByte()) + chain + byteArrayOf(net.size.toByte()) + net +
            recipientCommitment + assetId + dealId + ByteBuffer.allocate(8).putLong(amount.toLong()).array() +
            txid + ByteBuffer.allocate(8).putLong(locator.eventIndex).array() + ByteBuffer.allocate(8).putLong(inclusionHeight.toLong()).array()
    }

    fun eventId(eventBytes: ByteArray): ByteArray = Blake2b256.digest(eventBytes)
}
