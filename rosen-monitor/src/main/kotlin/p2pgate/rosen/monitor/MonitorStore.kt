package p2pgate.rosen.monitor

import java.math.BigInteger
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainStore
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.RosenIndexerSnapshot
import p2pgate.rosen.offchain.toHex

interface MonitorStore : ChainStore, AutoCloseable {
    val manifest: DeploymentManifest
    val issueSettings: MonitorIssueRules.Settings get() = MonitorIssueRules.Settings()
    val deploymentId: String get() = manifest.deploymentId.toHex()
    fun allDeals(): List<MonitoredDeal>
    fun allEvents(): List<MonitorDealEvent>
    fun allDisputes(): List<MonitoredDispute>
    fun allVaults(): List<MonitoredVault>
    fun allPools(): List<MonitoredPool>
    fun allIssues(): List<MonitorIssue>
    fun replaceChainIssues(evaluated: List<MonitorIssue>, height: Long, observedAt: Long)
    fun replaceRuntimeIssues(evaluated: List<MonitorIssue>, height: Long, observedAt: Long)
    fun nodeHeight(): Long
    fun recordNodeHeight(height: Long)
    fun reorgCount(): Long
    fun runtimeSamples(dealId: String? = null): List<RuntimeSample>
    fun recordRuntimeSample(sample: RuntimeSample)
    fun removeRuntimeSample(sample: RuntimeSample)
    fun traces(dealId: String? = null): List<CachedTrace>
    fun putTrace(trace: CachedTrace)
    fun trace(source: String, traceId: String): CachedTrace?

    fun deal(dealId: String): MonitoredDeal? = allDeals().firstOrNull { it.dealId == dealId }
    fun listDeals(filter: MonitorDealFilter): MonitorDealPage {
        val matches = allDeals().filter { deal ->
            (filter.state == null || deal.state == filter.state) &&
                (filter.serviceId == null || deal.serviceId == filter.serviceId) &&
                (filter.vaultId == null || deal.vaultId == filter.vaultId) &&
                (filter.sourceChain == null || deal.sourceChain == filter.sourceChain) &&
                (filter.sourceAsset.isNullOrBlank() || deal.sourceAsset == filter.sourceAsset) &&
                (filter.destinationChain == null || deal.destinationChain == filter.destinationChain) &&
                (filter.destinationAsset == null || deal.destinationAsset == filter.destinationAsset) &&
                (filter.disputed == null || deal.disputeKinds.isNotEmpty() == filter.disputed) &&
                (filter.fromHeight == null || deal.commitHeight >= filter.fromHeight) &&
                (filter.toHeight == null || deal.commitHeight <= filter.toHeight) &&
                (filter.fromSignedAt == null || deal.signedAt >= filter.fromSignedAt) &&
                (filter.toSignedAt == null || deal.signedAt <= filter.toSignedAt)
        }.sortedWith(compareByDescending<MonitoredDeal> { it.commitHeight }.thenBy { it.dealId })
        val items = matches.drop(filter.cursor).take(filter.limit)
        val next = filter.cursor + items.size
        return MonitorDealPage(items, if (next < matches.size) next.toString() else null)
    }

    fun dealDetails(dealId: String): MonitorDealDetails? = deal(dealId)?.let { deal ->
        MonitorDealDetails(
            deal,
            allEvents().filter { it.dealId == dealId }.sortedWith(compareBy({ it.height }, { it.transactionPosition }, { it.eventId })),
            allDisputes().filter { it.dealId == dealId }.sortedBy { it.openingHeight },
            allIssues().filter { it.dealId == dealId }.sortedByDescending { it.lastHeight },
            traces(dealId).map { it.summary }.sortedBy { it.traceId },
            runtimeSamples(dealId).sortedByDescending { it.observedAt },
        )
    }

    fun serviceStats(displayNames: Map<String, String> = emptyMap()): List<ServiceStats> {
        val serviceIds = (allVaults().map { it.serviceId } + allDeals().map { it.serviceId }).toSet()
        return serviceIds.map { serviceId ->
            val deals = allDeals().filter { it.serviceId == serviceId }
            val vaults = allVaults().filter { it.serviceId == serviceId }
            ServiceStats(
                deploymentId, serviceId, displayNames[serviceId] ?: serviceId,
                vaults.size,
                deals.count { it.currentBoxId != null },
                deals.count { it.state == MonitorDealState.SETTLED },
                deals.count { it.state == MonitorDealState.REFUNDED },
                deals.count { it.state == MonitorDealState.PAID_OUT },
                vaults.fold(BigInteger.ZERO) { sum, vault -> sum + vault.collateralAmount.toBigInteger() }.toString(),
                vaults.fold(BigInteger.ZERO) { sum, vault -> sum + vault.reservedCollateral.toBigInteger() }.toString(),
            )
        }.sortedBy { it.serviceId }
    }

    fun assetStats(): List<AssetStats> = allDeals().groupBy {
        listOf(it.sourceChain, it.sourceAsset, it.destinationChain, it.destinationAsset, it.state.name)
    }.map { (_, deals) ->
        val first = deals.first()
        AssetStats(
            deploymentId, first.sourceChain, first.sourceAsset, first.destinationChain, first.destinationAsset, first.state.name,
            deals.size,
            deals.fold(BigInteger.ZERO) { sum, deal -> sum + deal.sourceAmount.toBigInteger() }.toString(),
            deals.fold(BigInteger.ZERO) { sum, deal -> sum + deal.minimumReceiveAmount.toBigInteger() }.toString(),
            deals.fold(BigInteger.ZERO) { sum, deal -> sum + deal.payoutAmount.toBigInteger() }.toString(),
        )
    }.sortedWith(compareBy({ it.sourceChain }, { it.sourceAsset }, { it.destinationChain }, { it.destinationAsset }, { it.outcome }))

    fun overview(): MonitorOverview {
        val runtime = runtimeSamples()
        return MonitorOverview(
            deploymentId, cursorHeight().toLong(), nodeHeight(),
            allDeals().count { it.currentBoxId != null }, allDeals().count { it.currentBoxId == null },
            allDisputes().count { it.currentBoxId != null }, allIssues().count { it.active },
            allVaults().count { !it.withdrawn }, allPools().count { !it.dissolved },
            if (runtime.isEmpty()) null else runtime.all { it.healthy },
        )
    }

    override fun close() {}
}

class InMemoryMonitorStore(
    override val manifest: DeploymentManifest,
    private val startHeight: Int,
    override val issueSettings: MonitorIssueRules.Settings = MonitorIssueRules.Settings(),
) : MonitorStore {
    private var projection = MonitorProjection(manifest, startHeight)
    private val journal = mutableListOf<ChainTransaction>()
    private val snapshots = mutableMapOf<Int, RosenIndexerSnapshot>()
    private val blockIds = mutableMapOf<Int, String>()
    private val issues = mutableMapOf<String, MonitorIssue>()
    private val runtime = mutableMapOf<String, RuntimeSample>()
    private val traceFlows = mutableMapOf<String, CachedTrace>()
    private var cursor = startHeight - 1
    private var cursorHeader: String? = null
    private var nodeHeight = -1L
    private var reorgs = 0L

    @Synchronized
    override fun cursorHeight(): Int = cursor
    @Synchronized
    override fun cursorHeaderId(): String? = cursorHeader
    @Synchronized
    override fun blockIdAt(height: Int): String? = blockIds[height]
    @Synchronized
    override fun latestSnapshot(): RosenIndexerSnapshot? = snapshots.toSortedMap().values.lastOrNull()
    @Synchronized
    override fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot? = snapshots.filterKeys { it <= height }.toSortedMap().values.lastOrNull()
    @Synchronized
    override fun journalAfter(height: Int): List<ChainTransaction> = journal.filter { it.height > height }.sortedBy { it.height }

    @Synchronized
    override fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?) {
        block.transactions.forEachIndexed { position, transaction ->
            journal.removeAll { it.height == transaction.height && it.id == transaction.id }
            journal += transaction
            projection.apply(transaction, position)
        }
        journal.sortBy { it.height }
        cursor = block.height
        cursorHeader = block.id
        blockIds[block.height] = block.id
        if (snapshot != null) snapshots[block.height] = snapshot
        replaceChainIssues(MonitorIssueRules.evaluate(manifest, projection.deals.values, projection.disputes.values, projection.vaults.values, projection.pools.values, projection.events, block.height.toLong(), settings = issueSettings), block.height.toLong(), System.currentTimeMillis())
    }

    @Synchronized
    override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) {
        journal.removeAll { it.height > height }
        snapshots.keys.removeAll { it > height }
        blockIds.keys.removeAll { it > height }
        snapshots[height] = snapshot
        cursor = height
        cursorHeader = blockIds[height]
        reorgs++
        projection = MonitorProjection(manifest, startHeight)
        journal.groupBy { it.height }.toSortedMap().values.forEach { transactions ->
            transactions.forEachIndexed { position, transaction -> projection.apply(transaction, position) }
        }
        replaceChainIssues(MonitorIssueRules.evaluate(manifest, projection.deals.values, projection.disputes.values, projection.vaults.values, projection.pools.values, projection.events, height.toLong(), settings = issueSettings), height.toLong(), System.currentTimeMillis())
    }

    @Synchronized override fun allDeals(): List<MonitoredDeal> = projection.deals.values.toList()
    @Synchronized override fun allEvents(): List<MonitorDealEvent> = projection.events.toList()
    @Synchronized override fun allDisputes(): List<MonitoredDispute> = projection.disputes.values.toList()
    @Synchronized override fun allVaults(): List<MonitoredVault> = projection.vaults.values.toList()
    @Synchronized override fun allPools(): List<MonitoredPool> = projection.pools.values.toList()
    @Synchronized override fun allIssues(): List<MonitorIssue> = issues.values.toList()

    @Synchronized
    override fun replaceChainIssues(evaluated: List<MonitorIssue>, height: Long, observedAt: Long) =
        replaceIssues("chain:", evaluated, height, observedAt)

    @Synchronized
    override fun replaceRuntimeIssues(evaluated: List<MonitorIssue>, height: Long, observedAt: Long) =
        replaceIssues("runtime:", evaluated, height, observedAt)

    private fun replaceIssues(prefix: String, evaluated: List<MonitorIssue>, height: Long, observedAt: Long) {
        val activeKeys = evaluated.mapTo(mutableSetOf()) { it.key }
        issues.filterKeys { it.startsWith(prefix) }.forEach { (key, previous) ->
            if (key !in activeKeys && previous.active) issues[key] = previous.copy(active = false, lastHeight = height, lastObservedAt = observedAt)
        }
        evaluated.forEach { issue ->
            val previous = issues[issue.key]
            issues[issue.key] = issue.copy(
                firstHeight = previous?.firstHeight ?: issue.firstHeight,
                firstObservedAt = previous?.firstObservedAt ?: observedAt,
                lastHeight = height,
                lastObservedAt = observedAt,
                active = true,
            )
        }
    }

    @Synchronized override fun nodeHeight(): Long = nodeHeight
    @Synchronized override fun recordNodeHeight(height: Long) { nodeHeight = height }
    @Synchronized override fun reorgCount(): Long = reorgs
    @Synchronized override fun runtimeSamples(dealId: String?): List<RuntimeSample> = runtime.values.filter { dealId == null || it.objectId == dealId || it.dealId == dealId }
    @Synchronized override fun recordRuntimeSample(sample: RuntimeSample) { runtime["${sample.source}:${sample.kind}:${sample.objectId}"] = sample }
    @Synchronized override fun removeRuntimeSample(sample: RuntimeSample) { runtime.remove("${sample.source}:${sample.kind}:${sample.objectId}") }
    @Synchronized override fun traces(dealId: String?): List<CachedTrace> = traceFlows.values.filter { dealId == null || it.summary.dealId == dealId }
    @Synchronized override fun putTrace(trace: CachedTrace) { traceFlows["${trace.source}:${trace.summary.traceId}"] = trace }
    @Synchronized override fun trace(source: String, traceId: String): CachedTrace? = traceFlows["$source:$traceId"]
}
