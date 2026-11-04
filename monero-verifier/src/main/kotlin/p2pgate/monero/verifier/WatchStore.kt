package p2pgate.monero.verifier

import java.util.concurrent.ConcurrentHashMap

/**
 * Watch-set persistence (`phase-1-monero-oracle.md` §4.2). A JDBC-shaped
 * interface with an in-memory implementation for the pilot; PostgreSQL is the
 * documented follow-up (§9 Q2 — crash recovery of `POSTED` state is the
 * reason), so no JDBC dependency exists here.
 *
 * One active entry per `dealId`. `dealId` is the lowercase hex string of the
 * 32-byte id everywhere in this layer.
 */
enum class WatchStatus {
    WATCHING,
    PROOF_SUBMITTED,
    CONFIRMING,
    READY,
    POSTED,
    REJECTED,
    REORGED,
    EXPIRED,
}

class WatchEntry(
    val dealId: String,
    val dealTermsV2: ByteArray,
    /** The full Monero address — the watch set is the ONLY place it lives. Never log it. */
    val address: String,
    val addressBytes: ByteArray,
    val recipientHash: ByteArray,
    val amountPiconero: ULong,
    /** Unix seconds; an attestation request at or past this time is `expired`. */
    val expiresAt: Long,
    val minConfirmations: Int,
    val status: WatchStatus,
    /** Payment txid hex, attached once the proof verifies. Never logged. */
    val txid: String? = null,
    /** The tx proof string, stored for audit. Never logged, never in a /v1/ response. */
    val proof: String? = null,
    val inclusionHeight: Long? = null,
    /** Hash of the canonical block at [inclusionHeight], for the reorg check (§4.4). */
    val inclusionBlockHash: String? = null,
    val attestationBoxId: String? = null,
    val rejectReason: String? = null,
    val registeredAt: Long = 0L,
    val postedAt: Long? = null,
) {

    /** The identity fields a re-registration is compared on (§4.2 idempotency). */
    fun sameRegistrationAs(other: WatchEntry): Boolean =
        dealId == other.dealId &&
            dealTermsV2.contentEquals(other.dealTermsV2) &&
            address == other.address &&
            addressBytes.contentEquals(other.addressBytes) &&
            recipientHash.contentEquals(other.recipientHash) &&
            amountPiconero == other.amountPiconero &&
            expiresAt == other.expiresAt &&
            minConfirmations == other.minConfirmations

    /** Never carries the address, proof or txid (§4.7). */
    override fun toString(): String = "WatchEntry(dealId=$dealId, status=$status)"

    fun copy(
        status: WatchStatus = this.status,
        txid: String? = this.txid,
        proof: String? = this.proof,
        inclusionHeight: Long? = this.inclusionHeight,
        inclusionBlockHash: String? = this.inclusionBlockHash,
        attestationBoxId: String? = this.attestationBoxId,
        rejectReason: String? = this.rejectReason,
        postedAt: Long? = this.postedAt,
    ): WatchEntry = WatchEntry(
        dealId, dealTermsV2, address, addressBytes, recipientHash, amountPiconero,
        expiresAt, minConfirmations, status, txid, proof, inclusionHeight,
        inclusionBlockHash, attestationBoxId, rejectReason, registeredAt, postedAt,
    )
}

/** Re-registering a known dealId with different fields (§4.2 → HTTP 409). */
class WatchConflict(val dealId: String) : Exception("watch entry for this dealId already exists with different fields")

interface WatchStore {

    /**
     * Registers [entry]. Idempotent: the same `dealId` with identical fields
     * returns the existing entry; different fields throw [WatchConflict].
     */
    fun register(entry: WatchEntry): WatchEntry

    fun find(dealId: String): WatchEntry?

    fun update(entry: WatchEntry)

    /** The dealId [txid] is attached to, or null — the replay check (§4.3 step 7). */
    fun dealForTxid(txid: String): String?

    fun byStatus(vararg statuses: WatchStatus): List<WatchEntry>

    /** Epoch millis of the most recent POSTED transition, or null. */
    fun lastPostedAt(): Long?
}

class InMemoryWatchStore : WatchStore {

    private val entries = ConcurrentHashMap<String, WatchEntry>()
    private val txids = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastPosted: Long? = null

    override fun register(entry: WatchEntry): WatchEntry = synchronized(this) {
        val existing = entries[entry.dealId]
        if (existing != null) {
            if (!existing.sameRegistrationAs(entry)) throw WatchConflict(entry.dealId)
            return existing
        }
        entries[entry.dealId] = entry
        entry
    }

    override fun find(dealId: String): WatchEntry? = entries[dealId]

    override fun update(entry: WatchEntry) = synchronized(this) {
        val previous = entries[entry.dealId]
        entries[entry.dealId] = entry
        val txid = entry.txid
        if (txid != null && previous?.txid != txid) txids[txid] = entry.dealId
        if (entry.status == WatchStatus.POSTED && previous?.status != WatchStatus.POSTED) {
            lastPosted = entry.postedAt ?: System.currentTimeMillis()
        }
        Unit
    }

    override fun dealForTxid(txid: String): String? = txids[txid]

    override fun byStatus(vararg statuses: WatchStatus): List<WatchEntry> =
        entries.values.filter { it.status in statuses }

    override fun lastPostedAt(): Long? = lastPosted
}
