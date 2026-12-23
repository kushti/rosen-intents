package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import p2pgate.rosen.offchain.ProtocolEnvelope

/** Sends and receives protocol envelopes inside NIP-59 private Nostr messages. */
class PrivateNostrMessenger(
    private val gateway: NostrGateway,
    private val senderSecret: BigInteger,
) {
    suspend fun send(
        envelope: ProtocolEnvelope,
        rumorKind: Int,
        recipientPubkey: ByteArray,
        createdAt: Long,
        expiration: Long? = envelope.expiresAt.toLongOrNull(),
    ): NostrEvent {
        envelope.validate()
        val rumor = NostrEvent.unsigned(Bip340.publicKey(senderSecret), createdAt, rumorKind, emptyList(), kotlinx.serialization.json.Json.encodeToString(ProtocolEnvelope.serializer(), envelope))
        val metadataTags = buildList {
            add(listOf("trace", envelope.traceId))
            add(listOf("deployment", envelope.deploymentId))
            envelope.body["dealId"]?.toString()?.trim('"')?.takeIf { it.length == 64 }?.let { add(listOf("d", it)) }
        }
        val wrap = Nip59.wrap(rumor, senderSecret, recipientPubkey, createdAt, ephemeral = true, expiration = expiration, metadataTags = metadataTags)
        gateway.publish(wrap)
        return wrap
    }

    fun receive(wrap: NostrEvent, recipientSecret: BigInteger): ProtocolEnvelope {
        val rumor = Nip59.unwrap(wrap, recipientSecret)
        val envelope = kotlinx.serialization.json.Json.decodeFromString(ProtocolEnvelope.serializer(), rumor.content)
        envelope.validate()
        return envelope
    }
}
