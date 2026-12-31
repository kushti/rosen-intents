package p2pgate.rosen.service

import java.util.concurrent.ConcurrentHashMap
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainStore
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenIndexerSnapshot

enum class NonceReservation { RESERVED, ALREADY_RESERVED, CONFLICT }

interface ServiceStore : ChainStore, AutoCloseable {
    fun putQuote(quote: QuoteRecord)
    fun quote(quoteId: String): QuoteRecord?
    fun putDeal(deal: DealRecord)
    fun putDealWithNonce(deal: DealRecord, vaultId: String, nonce: Long): NonceReservation
    fun deal(dealId: String): DealRecord?
    fun listDeals(): List<DealRecord>
    fun reserveNonce(vaultId: String, nonce: Long, dealId: String): NonceReservation
    fun nonceDeal(vaultId: String, nonce: Long): String?
    fun request(identity: String, sender: String, requestId: String): StoredRequest?
    fun recordRequest(request: StoredRequest)
    fun upsertOperatorCatalog(catalog: OperatorCatalogRecord)
    fun operatorCatalog(poolId: String, operatorIndex: Int, now: Long): OperatorCatalogRecord?
    fun operatorCatalogCount(now: Long): Int
    fun nostrOutcome(eventId: String): String?
    fun recordNostrOutcome(eventId: String, outcome: String): Boolean
    fun recordPreDealStamp(record: PreDealStampRecord): Boolean
    fun preDealStamps(dealId: String): List<PreDealStampRecord>
    fun recordPaymentStamp(record: PaymentStampRecord): Boolean
    fun paymentStamps(dealId: String, reportKind: Int? = null, eventDigest: String? = null, reportHeight: Long? = null): List<PaymentStampRecord>
    fun insertAction(action: ServiceActionRecord)
    fun updateAction(action: ServiceActionRecord)
    fun action(id: String): ServiceActionRecord?
    fun actions(dealId: String? = null): List<ServiceActionRecord>
    fun conflictingActiveInputs(boxIds: Set<String>): Set<String>
    fun recordAudit(record: ServiceAuditRecord)
    fun recentAudit(limit: Int): List<ServiceAuditRecord>
    override fun close() {}
}

/**
 * Reopens confirmed actions whose transactions a rollback is about to remove, so that reconciliation settles them again.
 * When another active action already uses one of the boxes, the old action becomes REORGED instead.
 */
internal fun ServiceStore.reopenRolledBackActions(removedTransactionIds: Set<String>) {
    if (removedTransactionIds.isEmpty()) return
    actions().filter { it.state == ServiceOutboxState.CONFIRMED && it.broadcastId in removedTransactionIds }.forEach { action ->
        val replaced = conflictingActiveInputs(action.transaction.inputs.map { it.id }.toSet()).isNotEmpty()
        updateAction(action.copy(
            state = if (replaced) ServiceOutboxState.REORGED else ServiceOutboxState.BROADCAST,
            error = if (replaced) "not_on_canonical_chain" else null,
            updatedAt = System.currentTimeMillis() / 1000,
        ))
    }
}

class InMemoryServiceStore : ServiceStore {
    private val quotes = mutableMapOf<String, QuoteRecord>()
    private val deals = mutableMapOf<String, DealRecord>()
    private val nonces = mutableMapOf<String, String>()
    private val requests = mutableMapOf<String, StoredRequest>()
    private val catalogs = mutableMapOf<String, OperatorCatalogRecord>()
    private val nostr = ConcurrentHashMap<String, String>()
    private val preDeal = mutableMapOf<String, PreDealStampRecord>()
    private val payments = mutableMapOf<String, PaymentStampRecord>()
    private val actionRecords = mutableMapOf<String, ServiceActionRecord>()
    private val audits = mutableListOf<ServiceAuditRecord>()
    private val journal = mutableListOf<ChainTransaction>()
    private val snapshots = mutableMapOf<Int, RosenIndexerSnapshot>()
    private val blockIds = mutableMapOf<Int, String>()
    private var cursor = -1
    private var cursorHeader: String? = null

    @Synchronized override fun putQuote(quote: QuoteRecord) { quotes[quote.option.quoteId] = quote }
    @Synchronized override fun quote(quoteId: String): QuoteRecord? = quotes[quoteId]
    @Synchronized override fun putDeal(deal: DealRecord) { deals[deal.dealId] = deal }
    @Synchronized
    override fun putDealWithNonce(deal: DealRecord, vaultId: String, nonce: Long): NonceReservation {
        val key = "$vaultId:$nonce"
        val existing = nonces[key]
        if (existing != null) return if (existing == deal.dealId && deals[deal.dealId] == deal) NonceReservation.ALREADY_RESERVED else NonceReservation.CONFLICT
        nonces[key] = deal.dealId
        deals[deal.dealId] = deal
        return NonceReservation.RESERVED
    }
    @Synchronized override fun deal(dealId: String): DealRecord? = deals[dealId]
    @Synchronized override fun listDeals(): List<DealRecord> = deals.values.sortedBy(DealRecord::createdAt)

    @Synchronized
    override fun reserveNonce(vaultId: String, nonce: Long, dealId: String): NonceReservation {
        val key = "$vaultId:$nonce"
        val existing = nonces[key]
        if (existing != null) return if (existing == dealId) NonceReservation.ALREADY_RESERVED else NonceReservation.CONFLICT
        nonces[key] = dealId
        return NonceReservation.RESERVED
    }

    @Synchronized override fun nonceDeal(vaultId: String, nonce: Long): String? = nonces["$vaultId:$nonce"]
    @Synchronized override fun request(identity: String, sender: String, requestId: String): StoredRequest? = requests["$identity:$sender:$requestId"]
    @Synchronized override fun recordRequest(request: StoredRequest) {
        val key = "${request.identity}:${request.sender}:${request.requestId}"
        require(requests.putIfAbsent(key, request) == null) { "request id already exists" }
    }

    @Synchronized override fun upsertOperatorCatalog(catalog: OperatorCatalogRecord) {
        catalogs["${catalog.poolId}:${catalog.operatorIndex}"] = catalog
    }

    @Synchronized
    override fun operatorCatalog(poolId: String, operatorIndex: Int, now: Long): OperatorCatalogRecord? =
        catalogs["$poolId:$operatorIndex"]?.takeIf { it.catalog.expiresAt.toLong() > now }

    @Synchronized
    override fun operatorCatalogCount(now: Long): Int = catalogs.values.count { it.catalog.expiresAt.toLong() > now }

    override fun nostrOutcome(eventId: String): String? = nostr[eventId]
    override fun recordNostrOutcome(eventId: String, outcome: String): Boolean = nostr.putIfAbsent(eventId, outcome) == null

    @Synchronized
    override fun recordPreDealStamp(record: PreDealStampRecord): Boolean {
        val key = "${record.stamp.dealId}:${record.stamp.operatorIndex}"
        val existing = preDeal[key]
        if (existing != null) return existing == record
        preDeal[key] = record
        return true
    }

    @Synchronized override fun preDealStamps(dealId: String): List<PreDealStampRecord> =
        preDeal.values.filter { it.stamp.dealId == dealId }.sortedBy { it.stamp.operatorIndex }

    @Synchronized
    override fun recordPaymentStamp(record: PaymentStampRecord): Boolean {
        val stamp = record.stamp
        val key = "${stamp.dealId}:${stamp.reportKind}:${stamp.eventDigest}:${stamp.reportHeight}:${stamp.operatorIndex}"
        val existing = payments[key]
        if (existing != null) return existing == record
        payments[key] = record
        return true
    }

    @Synchronized
    override fun paymentStamps(dealId: String, reportKind: Int?, eventDigest: String?, reportHeight: Long?): List<PaymentStampRecord> =
        payments.values.filter {
            it.stamp.dealId == dealId && (reportKind == null || it.stamp.reportKind == reportKind) &&
                (eventDigest == null || it.stamp.eventDigest == eventDigest) &&
                (reportHeight == null || it.stamp.reportHeight == reportHeight.toString())
        }.sortedBy { it.stamp.operatorIndex }

    @Synchronized override fun insertAction(action: ServiceActionRecord) {
        require(actionRecords.putIfAbsent(action.id, action) == null) { "action already exists" }
    }
    @Synchronized override fun updateAction(action: ServiceActionRecord) {
        require(actionRecords.containsKey(action.id)) { "unknown action" }
        actionRecords[action.id] = action
    }
    @Synchronized override fun action(id: String): ServiceActionRecord? = actionRecords[id]
    @Synchronized override fun actions(dealId: String?): List<ServiceActionRecord> =
        actionRecords.values.filter { dealId == null || it.dealId == dealId }.sortedByDescending(ServiceActionRecord::createdAt)

    @Synchronized
    override fun conflictingActiveInputs(boxIds: Set<String>): Set<String> {
        val terminal = setOf(ServiceOutboxState.CONFIRMED, ServiceOutboxState.REORGED, ServiceOutboxState.CANCELLED)
        return actionRecords.values.filter { it.state !in terminal }
            .flatMap { it.transaction.inputs.map { input -> input.id } }.toSet().intersect(boxIds)
    }

    @Synchronized override fun recordAudit(record: ServiceAuditRecord) { audits += record }
    @Synchronized override fun recentAudit(limit: Int): List<ServiceAuditRecord> = audits.takeLast(limit).reversed()

    @Synchronized override fun cursorHeight(): Int = cursor
    @Synchronized override fun cursorHeaderId(): String? = cursorHeader
    @Synchronized override fun blockIdAt(height: Int): String? = blockIds[height]

    @Synchronized
    override fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?) {
        journal.removeAll { it.height == block.height }
        journal += block.transactions
        journal.sortBy(ChainTransaction::height)
        cursor = block.height
        cursorHeader = block.id
        blockIds[block.height] = block.id
        if (snapshot != null) snapshots[block.height] = snapshot
    }

    @Synchronized override fun latestSnapshot(): RosenIndexerSnapshot? = snapshots.toSortedMap().values.lastOrNull()
    @Synchronized override fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot? =
        snapshots.filterKeys { it <= height }.toSortedMap().values.lastOrNull()
    @Synchronized override fun journalAfter(height: Int): List<ChainTransaction> = journal.filter { it.height > height }.sortedBy(ChainTransaction::height)

    @Synchronized
    override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) {
        reopenRolledBackActions(journal.filter { it.height > height }.map { it.id }.toSet())
        journal.removeAll { it.height > height }
        snapshots.keys.removeAll { it > height }
        snapshots[height] = snapshot
        blockIds.keys.removeAll { it > height }
        cursor = height
        cursorHeader = blockIds[height]
    }
}
