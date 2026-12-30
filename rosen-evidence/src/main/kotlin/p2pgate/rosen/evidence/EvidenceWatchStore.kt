package p2pgate.rosen.evidence

import java.util.concurrent.ConcurrentHashMap

enum class EvidenceWatchStatus { WATCHING, CONFIRMING, SIGNED, REJECTED, REORGED, EXPIRED }

/**
 * One payment bound to a watch. [outputKeys] are the connector's names for
 * what the payment spends on the watch, such as a Monero one-time output; no
 * two watches of a chain may reserve the same one. It is null where the chain
 * has none or the row predates them. A binding always checks them against
 * the reservations of other watches, and reserves them only with [reservesOutputs].
 */
data class EvidencePayment(
    val locator: EventLocator,
    val proof: String?,
    val inclusionHeight: Long,
    val inclusionBlockHash: String,
    val outputKeys: List<String>? = null,
    val reservesOutputs: Boolean = false,
)

/** Result of [EvidenceWatchStore.bind]. [Bound] means the watch now holds this digest; anything else leaves the store unchanged. */
enum class EvidenceBindResult { Bound, AlreadyBound, LocatorTaken, OutputKeyTaken }

data class EvidenceWatch(
    val chainId: String,
    val dealId: String,
    val encodedTerms: ByteArray,
    val address: String,
    val recipientCommitment: ByteArray,
    val assetId: ByteArray,
    val reportKind: Int,
    val amount: ULong,
    val expiresAt: Long,
    val minConfirmations: Int,
    val status: EvidenceWatchStatus = EvidenceWatchStatus.WATCHING,
    val locator: EventLocator? = null,
    val proof: String? = null,
    val inclusionHeight: Long? = null,
    val inclusionBlockHash: String? = null,
    val eventDigest: String? = null,
    val rejectReason: String? = null,
    /**
     * All payments of a bound watch, in the connector's canonical order. Empty
     * for single-payment connectors and for rows written before payment sets;
     * [locator], [proof], [inclusionHeight] and [inclusionBlockHash] mirror the first.
     */
    val payments: List<EvidencePayment> = emptyList(),
) {
    /** The bound payments, including the single payment of a row without [payments]. */
    fun boundPayments(): List<EvidencePayment> = when {
        payments.isNotEmpty() -> payments
        locator != null && inclusionHeight != null && inclusionBlockHash != null ->
            listOf(EvidencePayment(locator, proof, inclusionHeight, inclusionBlockHash, null))
        else -> emptyList()
    }

    /** This watch with its binding removed and the registration kept. */
    fun unboundCopy(): EvidenceWatch = copy(
        status = EvidenceWatchStatus.WATCHING, locator = null, proof = null, inclusionHeight = null,
        inclusionBlockHash = null, eventDigest = null, payments = emptyList(),
    )

    fun sameRegistration(other: EvidenceWatch): Boolean =
        chainId == other.chainId && dealId == other.dealId && encodedTerms.contentEquals(other.encodedTerms) &&
            address == other.address && recipientCommitment.contentEquals(other.recipientCommitment) &&
            assetId.contentEquals(other.assetId) && reportKind == other.reportKind && amount == other.amount &&
            expiresAt == other.expiresAt && minConfirmations == other.minConfirmations

    override fun toString(): String = "EvidenceWatch(chainId=$chainId,dealId=$dealId,reportKind=$reportKind,status=$status)"
}

interface EvidenceWatchStore {
    fun register(entry: EvidenceWatch): EvidenceWatch
    fun find(chainId: String, dealId: String, reportKind: Int): EvidenceWatch?
    fun findByDeal(dealId: String): List<EvidenceWatch>
    fun findByDigest(dealId: String, reportKind: Int?, eventDigest: String): EvidenceWatch?
    fun update(entry: EvidenceWatch)

    /**
     * Ties [entry] (its payments, digest and status) to the watch in one atomic
     * step that judges the stored watch, never the caller's copy of it.
     *
     * A watch without a digest takes the binding if it is not REJECTED, REORGED
     * or EXPIRED and no locator or output key of the set is reserved by
     * another watch on this chain. A watch is a deal and a report kind: the
     * other report kind of the same deal is another watch. Every locator is
     * then reserved for this watch, and so are the output keys of every payment
     * with [EvidencePayment.reservesOutputs]. A watch that already holds the same digest keeps its stored
     * payments: the only change possible is CONFIRMING to SIGNED, when [entry]
     * asks for SIGNED. A SIGNED watch is never written again here. Any other
     * digest is refused.
     */
    fun bind(entry: EvidenceWatch): EvidenceBindResult

    /** Drops a binding that is still CONFIRMING under [entry]'s digest, and releases its claims. Anything else is left alone. */
    fun unbind(entry: EvidenceWatch)

    /**
     * Sets the status of the stored watch to REORGED or EXPIRED and changes
     * nothing else. It applies only while the stored watch still holds
     * [entry]'s digest (or none, if [entry] has none) and is not already
     * REJECTED, REORGED or EXPIRED. A SIGNED watch can become REORGED and
     * never EXPIRED: its stamp may still be in use. Returns whether it applied.
     */
    fun transition(entry: EvidenceWatch, status: EvidenceWatchStatus): Boolean
    fun dealForLocator(chainId: String, locator: EventLocator): String?
    fun byStatus(chainId: String? = null, vararg statuses: EvidenceWatchStatus): List<EvidenceWatch>
}

class EvidenceWatchConflict : Exception("watch entry already exists with different fields")

class InMemoryEvidenceWatchStore : EvidenceWatchStore {
    private val entries = ConcurrentHashMap<String, EvidenceWatch>()
    /** Who holds a locator or an output key: a deal and a report kind. */
    private data class Owner(val dealId: String, val reportKind: Int)

    private val locators = ConcurrentHashMap<String, Owner>()
    private val outputKeys = ConcurrentHashMap<String, Owner>()

    private fun ownerOf(entry: EvidenceWatch) = Owner(entry.dealId, entry.reportKind)

    override fun register(entry: EvidenceWatch): EvidenceWatch = synchronized(this) {
        val key = key(entry.chainId, entry.dealId, entry.reportKind)
        val existing = entries[key]
        if (existing != null) {
            if (!existing.sameRegistration(entry)) throw EvidenceWatchConflict()
            return existing
        }
        entries[key] = entry
        entry.locator?.let { locators[locatorKey(entry.chainId, it)] = ownerOf(entry) }
        entry
    }

    override fun find(chainId: String, dealId: String, reportKind: Int): EvidenceWatch? = entries[key(chainId, dealId, reportKind)]
    override fun findByDeal(dealId: String): List<EvidenceWatch> = entries.values.filter { it.dealId == dealId }
    override fun findByDigest(dealId: String, reportKind: Int?, eventDigest: String): EvidenceWatch? = entries.values.firstOrNull {
        it.dealId == dealId && (reportKind == null || it.reportKind == reportKind) && it.eventDigest == eventDigest
    }

    override fun update(entry: EvidenceWatch) = synchronized(this) {
        val key = key(entry.chainId, entry.dealId, entry.reportKind)
        val previous = entries[key]
        entries[key] = entry
        entry.locator?.let { locator ->
            if (previous?.locator != locator) locators[locatorKey(entry.chainId, locator)] = ownerOf(entry)
        }
        Unit
    }

    override fun bind(entry: EvidenceWatch): EvidenceBindResult = synchronized(this) {
        val key = key(entry.chainId, entry.dealId, entry.reportKind)
        val stored = entries[key] ?: return EvidenceBindResult.AlreadyBound
        val digest = entry.eventDigest ?: return EvidenceBindResult.AlreadyBound
        if (stored.status in TERMINAL) return EvidenceBindResult.AlreadyBound
        if (stored.eventDigest != null) {
            if (stored.eventDigest != digest) return EvidenceBindResult.AlreadyBound
            // Same digest: the stored payments stay; CONFIRMING may become SIGNED, SIGNED never changes.
            if (entry.status == EvidenceWatchStatus.SIGNED && stored.status == EvidenceWatchStatus.CONFIRMING) {
                entries[key] = stored.copy(status = EvidenceWatchStatus.SIGNED)
            }
            return EvidenceBindResult.Bound
        }
        val payments = entry.boundPayments()
        val me = ownerOf(entry)
        if (payments.any { locators[locatorKey(entry.chainId, it.locator)].let { owner -> owner != null && owner != me } }) {
            return EvidenceBindResult.LocatorTaken
        }
        val taken = payments.any { payment ->
            payment.outputKeys.orEmpty().any { outputKeys["${entry.chainId}:$it"].let { owner -> owner != null && owner != me } }
        }
        if (taken) return EvidenceBindResult.OutputKeyTaken
        payments.forEach { payment ->
            locators[locatorKey(entry.chainId, payment.locator)] = me
            if (payment.reservesOutputs) payment.outputKeys.orEmpty().forEach { outputKeys["${entry.chainId}:$it"] = me }
        }
        entries[key] = entry
        EvidenceBindResult.Bound
    }

    override fun unbind(entry: EvidenceWatch) {
        synchronized(this) {
            val key = key(entry.chainId, entry.dealId, entry.reportKind)
            val stored = entries[key] ?: return
            if (stored.eventDigest == null || stored.eventDigest != entry.eventDigest || stored.status != EvidenceWatchStatus.CONFIRMING) return
            val me = ownerOf(entry)
            stored.boundPayments().forEach { payment ->
                locators.remove(locatorKey(entry.chainId, payment.locator), me)
                payment.outputKeys.orEmpty().forEach { outputKeys.remove("${entry.chainId}:$it", me) }
            }
            entries[key] = stored.unboundCopy()
        }
    }

    override fun transition(entry: EvidenceWatch, status: EvidenceWatchStatus): Boolean = synchronized(this) {
        require(status == EvidenceWatchStatus.REORGED || status == EvidenceWatchStatus.EXPIRED) { "not a final status" }
        val key = key(entry.chainId, entry.dealId, entry.reportKind)
        val stored = entries[key] ?: return false
        if (stored.eventDigest != entry.eventDigest || stored.status in TERMINAL) return false
        if (status == EvidenceWatchStatus.EXPIRED && stored.status == EvidenceWatchStatus.SIGNED) return false
        entries[key] = stored.copy(status = status)
        true
    }

    override fun dealForLocator(chainId: String, locator: EventLocator): String? = locators[locatorKey(chainId, locator)]?.dealId

    override fun byStatus(chainId: String?, vararg statuses: EvidenceWatchStatus): List<EvidenceWatch> = entries.values.filter {
        (chainId == null || it.chainId == chainId) && (statuses.isEmpty() || it.status in statuses)
    }

    private companion object {
        val TERMINAL = setOf(EvidenceWatchStatus.REJECTED, EvidenceWatchStatus.REORGED, EvidenceWatchStatus.EXPIRED)
    }

    private fun key(chainId: String, dealId: String, reportKind: Int) = "$chainId:$dealId:$reportKind"
    private fun locatorKey(chainId: String, locator: EventLocator) = "$chainId:${locator.transactionId}:${locator.eventIndex}"
}
