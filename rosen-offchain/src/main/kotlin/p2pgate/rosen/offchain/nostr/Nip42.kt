package p2pgate.rosen.offchain.nostr

import java.math.BigInteger

/** Creates NIP-42 relay authentication events. */
object Nip42 {
    const val AUTH_KIND = 22242

    fun authEvent(secret: BigInteger, relayUrl: String, challenge: String, createdAt: Long): NostrEvent =
        NostrEvent.sign(secret, createdAt, AUTH_KIND, listOf(listOf("relay", relayUrl), listOf("challenge", challenge)), "")
}
