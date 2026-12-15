package p2pgate.rosen.evidence

import java.util.concurrent.ConcurrentHashMap

enum class EvidenceWatchStatus { WATCHING, CONFIRMING, SIGNED, REJECTED, REORGED, EXPIRED }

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
) {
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
    fun dealForLocator(chainId: String, locator: EventLocator): String?
    fun byStatus(chainId: String? = null, vararg statuses: EvidenceWatchStatus): List<EvidenceWatch>
}

class EvidenceWatchConflict : Exception("watch entry already exists with different fields")

class InMemoryEvidenceWatchStore : EvidenceWatchStore {
    private val entries = ConcurrentHashMap<String, EvidenceWatch>()
    private val locators = ConcurrentHashMap<String, String>()

    override fun register(entry: EvidenceWatch): EvidenceWatch = synchronized(this) {
        val key = key(entry.chainId, entry.dealId, entry.reportKind)
        val existing = entries[key]
        if (existing != null) {
            if (!existing.sameRegistration(entry)) throw EvidenceWatchConflict()
            return existing
        }
        entries[key] = entry
        entry.locator?.let { locators[locatorKey(entry.chainId, it)] = entry.dealId }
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
            if (previous?.locator != locator) locators[locatorKey(entry.chainId, locator)] = entry.dealId
        }
        Unit
    }

    override fun dealForLocator(chainId: String, locator: EventLocator): String? = locators[locatorKey(chainId, locator)]

    override fun byStatus(chainId: String?, vararg statuses: EvidenceWatchStatus): List<EvidenceWatch> = entries.values.filter {
        (chainId == null || it.chainId == chainId) && (statuses.isEmpty() || it.status in statuses)
    }

    private fun key(chainId: String, dealId: String, reportKind: Int) = "$chainId:$dealId:$reportKind"
    private fun locatorKey(chainId: String, locator: EventLocator) = "$chainId:${locator.transactionId}:${locator.eventIndex}"
}
