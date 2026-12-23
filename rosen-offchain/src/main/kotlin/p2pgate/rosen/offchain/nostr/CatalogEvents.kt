package p2pgate.rosen.offchain.nostr

import java.math.BigInteger
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.IdentityCertificates
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

@Serializable
data class RosenCatalog(
    val deploymentId: String,
    val objectId: String,
    val nostrPubkey: String,
    val certificate: String,
    val expiresAt: String,
    val relays: List<String>,
    val operatorIndex: Int? = null,
    val supportedChains: List<Int> = emptyList(),
    val supportedAssets: List<String> = emptyList(),
    val limits: Map<String, String> = emptyMap(),
)

@Serializable
data class EquivocationEvidence(
    val deploymentId: String,
    val vaultId: String,
    val nonce: String,
    val attestationPoolId: String,
    val firstTerms: String,
    val secondTerms: String,
    val firstServiceSignature: String,
    val secondServiceSignature: String,
    val stamps: List<PreDealStamp>,
)

/** Stores the newest valid, unexpired catalog records with deterministic replacement ordering. */
class CatalogBook {
    private data class Entry(val createdAt: Long, val eventId: String, val catalog: RosenCatalog)
    private val catalogs = mutableMapOf<String, Entry>()

    @Synchronized
    fun accept(
        event: NostrEvent,
        expectedKind: Int,
        protocolKey: ByteArray,
        deploymentId: ByteArray,
        objectId: ByteArray,
        now: Long,
    ): Boolean {
        if (event.kind != expectedKind || !event.verify() || event.pubkey.length != 64) return false
        val catalog = runCatching { Json.decodeFromString(RosenCatalog.serializer(), event.content) }.getOrElse { return false }
        val expiry = catalog.expiresAt.toLongOrNull() ?: return false
        if (catalog.deploymentId != deploymentId.toHex() || catalog.objectId != objectId.toHex() || expiry <= now || catalog.relays.distinct().size < 2 || catalog.relays.any { !it.startsWith("wss://") }) return false
        if (event.pubkey != catalog.nostrPubkey || event.tag("d") != catalog.objectId) return false
        val message = IdentityCertificates.nostrMessage(deploymentId, catalog.nostrPubkey.hexToBytes(), expiry)
        if (!RosenSchnorr.verify(protocolKey, message, catalog.certificate.hexToBytes())) return false
        val key = "${event.kind}:${event.pubkey}:${catalog.objectId}"
        val previous = catalogs[key]
        if (previous != null && (event.createdAt < previous.createdAt || (event.createdAt == previous.createdAt && event.id >= previous.eventId))) return false
        catalogs[key] = Entry(event.createdAt, event.id, catalog)
        return true
    }

    @Synchronized
    fun current(kind: Int, objectId: ByteArray, now: Long): RosenCatalog? =
        catalogs.entries.firstOrNull {
            it.key.startsWith("$kind:") && it.value.catalog.objectId == objectId.toHex() && it.value.catalog.expiresAt.toLong() > now
        }?.value?.catalog
}

/** Publishes and validates service-equivocation evidence and its attestation quorum. */
object EvidenceEvents {
    fun publish(secret: BigInteger, createdAt: Long, evidence: EquivocationEvidence): NostrEvent =
        NostrEvent.sign(secret, createdAt, RosenEventKinds.EVIDENCE, listOf(listOf("d", evidence.vaultId)), Json.encodeToString(EquivocationEvidence.serializer(), evidence))

    fun validate(event: NostrEvent, disputeMinNanoErg: Long, serviceKey: ByteArray, attestationPoolId: ByteArray, operatorKeys: List<ByteArray>): Boolean {
        if (event.kind != RosenEventKinds.EVIDENCE || !event.verify()) return false
        val evidence = runCatching { Json.decodeFromString(EquivocationEvidence.serializer(), event.content) }.getOrElse { return false }
        val first = runCatching { RosenDealTerms.decode(evidence.firstTerms.hexToBytes(), disputeMinNanoErg) }.getOrElse { return false }
        val second = runCatching { RosenDealTerms.decode(evidence.secondTerms.hexToBytes(), disputeMinNanoErg) }.getOrElse { return false }
        if (!first.vaultId.contentEquals(second.vaultId) || first.nonce != second.nonce || first.dealId.contentEquals(second.dealId)) return false
        if (evidence.vaultId != first.vaultId.toHex() || evidence.nonce != first.nonce.toString() || evidence.attestationPoolId != attestationPoolId.toHex()) return false
        if (!RosenSchnorr.verify(serviceKey, RosenProtocol.serviceMessage(first.encode()), evidence.firstServiceSignature.hexToBytes()) ||
            !RosenSchnorr.verify(serviceKey, RosenProtocol.serviceMessage(second.encode()), evidence.secondServiceSignature.hexToBytes())
        ) return false
        val message = RosenProtocol.preDealMessage(attestationPoolId, first.dealId)
        val valid = evidence.stamps.filter { it.dealId == first.dealId.toHex() && it.poolId == attestationPoolId.toHex() }
            .distinctBy { it.operatorIndex }.count { stamp ->
                verifyOperatorStamp(operatorKeys, message, stamp.operatorIndex, stamp.signature)
            }
        return valid >= 5
    }
}
