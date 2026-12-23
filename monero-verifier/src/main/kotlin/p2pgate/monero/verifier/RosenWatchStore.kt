package p2pgate.monero.verifier

import java.util.concurrent.ConcurrentHashMap

enum class RosenWatchStatus { WATCHING, CONFIRMING, SIGNED, REJECTED, REORGED, EXPIRED }

data class RosenWatchEntry(
    val dealId: String,
    val encodedTerms: ByteArray,
    val address: String,
    val reportKind: Int,
    val amountPiconero: ULong,
    val expiresAt: Long,
    val minConfirmations: Int,
    val status: RosenWatchStatus = RosenWatchStatus.WATCHING,
    val txid: String? = null,
    val proof: String? = null,
    val inclusionHeight: Long? = null,
    val inclusionBlockHash: String? = null,
    val eventDigest: String? = null,
    val rejectReason: String? = null,
) {
    fun sameRegistration(other: RosenWatchEntry): Boolean =
        dealId == other.dealId && encodedTerms.contentEquals(other.encodedTerms) && address == other.address &&
            reportKind == other.reportKind && amountPiconero == other.amountPiconero && expiresAt == other.expiresAt &&
            minConfirmations == other.minConfirmations

    override fun toString(): String = "RosenWatchEntry(dealId=$dealId,status=$status)"
}

interface RosenWatchStore {
    fun register(entry: RosenWatchEntry): RosenWatchEntry
    fun find(dealId: String): RosenWatchEntry?
    fun find(dealId: String, reportKind: Int): RosenWatchEntry? = find(dealId)?.takeIf { it.reportKind == reportKind }
    fun update(entry: RosenWatchEntry)
    fun dealForTxid(txid: String): String?
    fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry>
}

class RosenWatchConflict : Exception("watch entry already exists with different fields")

class InMemoryRosenWatchStore : RosenWatchStore {
    private val entries = ConcurrentHashMap<String, RosenWatchEntry>()
    private val txids = ConcurrentHashMap<String, String>()

    override fun register(entry: RosenWatchEntry): RosenWatchEntry = synchronized(this) {
        val existing = entries[entry.dealId]
        if (existing != null) {
            if (!existing.sameRegistration(entry)) throw RosenWatchConflict()
            return existing
        }
        entries[entry.dealId] = entry
        entry
    }

    override fun find(dealId: String): RosenWatchEntry? = entries[dealId]

    override fun update(entry: RosenWatchEntry) = synchronized(this) {
        val previous = entries[entry.dealId]
        entries[entry.dealId] = entry
        val txid = entry.txid
        if (txid != null && previous?.txid != txid) txids[txid] = entry.dealId
        Unit
    }

    override fun dealForTxid(txid: String): String? = txids[txid]
    override fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry> = entries.values.filter { it.status in statuses }
}
