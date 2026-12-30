package p2pgate.monero.verifier

import java.util.concurrent.ConcurrentHashMap

enum class RosenWatchStatus { WATCHING, CONFIRMING, SIGNED, REJECTED, REORGED, EXPIRED }

/**
 * One Monero payment bound to a watch.
 *
 * [outputKeys] names the outputs that pay the deal address, each as
 * `<address spend key><address view key>:<one-time output key>` in lowercase
 * hex, so two deals meet on an entry only when the same address is paid with
 * the same one-time key. It is null only for rows written before output keys
 * were stored. [reservesOutputs] is true when the payer made the tx proof:
 * only then does the binding reserve [outputKeys] for this deal.
 */
data class RosenWatchPayment(
    val txid: String,
    val proof: String,
    val inclusionHeight: Long,
    val inclusionBlockHash: String,
    val outputKeys: List<String>?,
    val reservesOutputs: Boolean = false,
)

/** Result of [RosenWatchStore.bind]. [Bound] means the watch now holds this digest; anything else leaves the store unchanged. */
enum class RosenBindResult { Bound, AlreadyBound, TxidTaken, OutputKeyTaken, Unsupported }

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
    /**
     * The bound payments, sorted by txid. Empty until a binding exists and for
     * rows written before several payments were supported; [txid], [proof],
     * [inclusionHeight] and [inclusionBlockHash] always mirror the first one.
     */
    val payments: List<RosenWatchPayment> = emptyList(),
) {
    /** True once this watch is tied to one payment set and digest. Only that set may be signed afterwards. */
    val bound: Boolean get() = eventDigest != null

    /** The bound payments, including the single payment of a row that predates [payments]. */
    fun boundPayments(): List<RosenWatchPayment> = when {
        payments.isNotEmpty() -> payments
        txid != null && inclusionHeight != null && inclusionBlockHash != null ->
            listOf(RosenWatchPayment(txid, proof.orEmpty(), inclusionHeight, inclusionBlockHash, null))
        else -> emptyList()
    }

    fun sameRegistration(other: RosenWatchEntry): Boolean =
        dealId == other.dealId && encodedTerms.contentEquals(other.encodedTerms) && address == other.address &&
            reportKind == other.reportKind && amountPiconero == other.amountPiconero && expiresAt == other.expiresAt &&
            minConfirmations == other.minConfirmations

    /** This watch with its binding removed and the registration kept. */
    fun unboundCopy(): RosenWatchEntry = copy(
        status = RosenWatchStatus.WATCHING, txid = null, proof = null, inclusionHeight = null,
        inclusionBlockHash = null, eventDigest = null, payments = emptyList(),
    )

    override fun toString(): String = "RosenWatchEntry(dealId=$dealId,status=$status)"
}

interface RosenWatchStore {
    fun register(entry: RosenWatchEntry): RosenWatchEntry
    fun find(dealId: String): RosenWatchEntry?
    fun find(dealId: String, reportKind: Int): RosenWatchEntry? = find(dealId)?.takeIf { it.reportKind == reportKind }
    fun update(entry: RosenWatchEntry)

    /**
     * Ties [entry] (its payments, digest and status) to the watch, as one atomic
     * step that judges the stored watch, never the caller's copy of it.
     *
     * A watch without a digest takes the binding if it is not REJECTED, REORGED
     * or EXPIRED and no txid or output key of the set is reserved by another
     * watch. The txids are then reserved for this watch, and so are the output
     * keys of every payment with [RosenWatchPayment.reservesOutputs]. A watch that
     * already holds the same digest keeps its stored payments: the only change
     * possible is CONFIRMING to SIGNED, when [entry] asks for SIGNED. A SIGNED
     * watch is never written again here. Any other digest is refused. A store
     * that cannot hold several payments returns [RosenBindResult.Unsupported]
     * for a set of two or more.
     */
    fun bind(entry: RosenWatchEntry): RosenBindResult

    /** Drops a binding that is still CONFIRMING under [entry]'s digest, and releases its claims. Anything else is left alone. */
    fun unbind(entry: RosenWatchEntry)

    /**
     * Sets the status of the stored watch to REORGED or EXPIRED and changes
     * nothing else. It applies only while the stored watch still holds
     * [entry]'s digest (or none, if [entry] has none) and is not already
     * REJECTED, REORGED or EXPIRED. A SIGNED watch can become REORGED and
     * never EXPIRED: its stamp may still be in use. Returns whether it applied.
     */
    fun transition(entry: RosenWatchEntry, status: RosenWatchStatus): Boolean
    fun dealForTxid(txid: String): String?
    fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry>
}

class RosenWatchConflict : Exception("watch entry already exists with different fields")

class InMemoryRosenWatchStore : RosenWatchStore {
    private val entries = ConcurrentHashMap<String, RosenWatchEntry>()
    private val txids = ConcurrentHashMap<String, String>()
    private val outputKeys = ConcurrentHashMap<String, String>()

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

    override fun bind(entry: RosenWatchEntry): RosenBindResult = synchronized(this) {
        val stored = entries[entry.dealId] ?: return RosenBindResult.AlreadyBound
        val digest = entry.eventDigest ?: return RosenBindResult.AlreadyBound
        if (stored.reportKind != entry.reportKind) return RosenBindResult.AlreadyBound
        if (stored.status in TERMINAL) return RosenBindResult.AlreadyBound
        if (stored.eventDigest != null) {
            if (stored.eventDigest != digest) return RosenBindResult.AlreadyBound
            // Same digest: the stored payments stay; CONFIRMING may become SIGNED, SIGNED never changes.
            if (entry.status == RosenWatchStatus.SIGNED && stored.status == RosenWatchStatus.CONFIRMING) {
                entries[entry.dealId] = stored.copy(status = RosenWatchStatus.SIGNED)
            }
            return RosenBindResult.Bound
        }
        val payments = entry.boundPayments()
        if (payments.any { txids[it.txid].let { owner -> owner != null && owner != entry.dealId } }) return RosenBindResult.TxidTaken
        if (payments.any { payment -> payment.outputKeys.orEmpty().any { outputKeys[it].let { owner -> owner != null && owner != entry.dealId } } }) {
            return RosenBindResult.OutputKeyTaken
        }
        payments.forEach { payment ->
            txids[payment.txid] = entry.dealId
            if (payment.reservesOutputs) payment.outputKeys.orEmpty().forEach { outputKeys[it] = entry.dealId }
        }
        entries[entry.dealId] = entry
        RosenBindResult.Bound
    }

    override fun unbind(entry: RosenWatchEntry) {
        synchronized(this) {
            val stored = entries[entry.dealId] ?: return
            if (stored.reportKind != entry.reportKind) return
            if (stored.eventDigest == null || stored.eventDigest != entry.eventDigest || stored.status != RosenWatchStatus.CONFIRMING) return
            stored.boundPayments().forEach { payment ->
                txids.remove(payment.txid, entry.dealId)
                payment.outputKeys.orEmpty().forEach { outputKeys.remove(it, entry.dealId) }
            }
            entries[entry.dealId] = stored.unboundCopy()
        }
    }

    override fun transition(entry: RosenWatchEntry, status: RosenWatchStatus): Boolean = synchronized(this) {
        require(status == RosenWatchStatus.REORGED || status == RosenWatchStatus.EXPIRED) { "not a final status" }
        val stored = entries[entry.dealId] ?: return false
        if (stored.reportKind != entry.reportKind || stored.eventDigest != entry.eventDigest || stored.status in TERMINAL) return false
        if (status == RosenWatchStatus.EXPIRED && stored.status == RosenWatchStatus.SIGNED) return false
        entries[entry.dealId] = stored.copy(status = status)
        true
    }

    override fun dealForTxid(txid: String): String? = txids[txid]
    override fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry> = entries.values.filter { it.status in statuses }

    private companion object {
        val TERMINAL = setOf(RosenWatchStatus.REJECTED, RosenWatchStatus.REORGED, RosenWatchStatus.EXPIRED)
    }
}
