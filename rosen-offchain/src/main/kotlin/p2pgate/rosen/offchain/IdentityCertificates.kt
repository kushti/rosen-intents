package p2pgate.rosen.offchain

import java.math.BigInteger
import java.nio.ByteBuffer
import p2pgate.dealprotocol.Blake2b256

object IdentityCertificates {
    val NOSTR_DOMAIN = "RIC1".encodeToByteArray()
    val DEAL_KEY_DOMAIN = "RIDK1".encodeToByteArray()

    fun nostrMessage(deploymentId: ByteArray, nostrPubkey: ByteArray, expiresAt: Long): ByteArray =
        NOSTR_DOMAIN + deploymentId.requireSize(32, "deploymentId") +
            nostrPubkey.requireSize(32, "nostrPubkey") + ByteBuffer.allocate(8).putLong(expiresAt).array()

    fun dealKeyMessage(deploymentId: ByteArray, dealId: ByteArray, encryptionPubkey: ByteArray, expiresAt: Long): ByteArray =
        DEAL_KEY_DOMAIN + deploymentId.requireSize(32, "deploymentId") + dealId.requireSize(32, "dealId") +
            encryptionPubkey.requireSize(32, "encryptionPubkey") + ByteBuffer.allocate(8).putLong(expiresAt).array()

    fun issueNostr(secret: BigInteger, deploymentId: ByteArray, nostrPubkey: ByteArray, expiresAt: Long): ByteArray =
        RosenSchnorr.sign(secret, nostrMessage(deploymentId, nostrPubkey, expiresAt))

    fun issueDealKey(secret: BigInteger, deploymentId: ByteArray, dealId: ByteArray, encryptionPubkey: ByteArray, expiresAt: Long): ByteArray =
        RosenSchnorr.sign(secret, dealKeyMessage(deploymentId, dealId, encryptionPubkey, expiresAt))

    fun messageId(parts: Collection<ByteArray>): ByteArray = Blake2b256.digest(*parts.toTypedArray())
}
