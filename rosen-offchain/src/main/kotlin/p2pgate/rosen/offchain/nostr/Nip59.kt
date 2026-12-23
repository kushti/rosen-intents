package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import java.security.SecureRandom
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

/** Wraps and unwraps private Nostr rumors using NIP-59 seals and gift wraps. */
object Nip59 {
    private val random = SecureRandom()

    fun wrap(
        rumor: NostrEvent,
        senderSecret: BigInteger,
        recipientPubkey: ByteArray,
        createdAt: Long,
        ephemeral: Boolean = true,
        expiration: Long? = null,
        metadataTags: List<List<String>> = emptyList(),
    ): NostrEvent {
        require(rumor.isUnsignedRumor() && rumor.pubkey == Bip340.publicKey(senderSecret).toHex()) { "invalid rumor" }
        val sealContent = Nip44.encrypt(rumor.json(), senderSecret, recipientPubkey)
        val seal = NostrEvent.sign(senderSecret, createdAt, RosenEventKinds.SEAL, emptyList(), sealContent)
        val wrapperSecret = randomSecret()
        val tags = mutableListOf(listOf("p", recipientPubkey.toHex())).apply {
            addAll(metadataTags)
            expiration?.let { add(listOf("expiration", it.toString())) }
        }
        val wrapContent = Nip44.encrypt(seal.json(), wrapperSecret, recipientPubkey)
        return NostrEvent.sign(wrapperSecret, createdAt, if (ephemeral) RosenEventKinds.EPHEMERAL_GIFT_WRAP else RosenEventKinds.GIFT_WRAP, tags, wrapContent)
    }

    fun unwrap(wrap: NostrEvent, recipientSecret: BigInteger): NostrEvent {
        require(wrap.kind == RosenEventKinds.GIFT_WRAP || wrap.kind == RosenEventKinds.EPHEMERAL_GIFT_WRAP) { "not a NIP59 gift wrap" }
        require(wrap.verify()) { "invalid gift-wrap signature" }
        val sealText = Nip44.decryptToString(wrap.content, recipientSecret, wrap.pubkey.hexToBytes())
        val seal = NostrEvent.parse(sealText)
        require(seal.kind == RosenEventKinds.SEAL && seal.tags.isEmpty() && seal.verify()) { "invalid NIP59 seal" }
        val rumorText = Nip44.decryptToString(seal.content, recipientSecret, seal.pubkey.hexToBytes())
        val rumor = NostrEvent.parse(rumorText)
        require(rumor.isUnsignedRumor() && rumor.id == rumor.computeId()) { "invalid NIP59 rumor" }
        require(rumor.pubkey == seal.pubkey) { "seal and rumor authors differ" }
        return rumor
    }

    private fun randomSecret(): BigInteger {
        val order = org.bouncycastle.asn1.sec.SECNamedCurves.getByName("secp256k1").n
        while (true) {
            val candidate = BigInteger(1, ByteArray(32).also(random::nextBytes))
            if (candidate.signum() > 0 && candidate < order) return candidate
        }
    }
}
