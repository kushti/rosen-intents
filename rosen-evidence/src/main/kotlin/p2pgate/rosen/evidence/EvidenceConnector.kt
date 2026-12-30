package p2pgate.rosen.evidence

import p2pgate.rosen.offchain.PaymentRequest
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

data class EventLocator(val transactionId: String, val eventIndex: Long = 0)
data class WatchRequest(
    val encodedTerms: ByteArray,
    val address: String,
    val reportKind: Int,
    val expiresAt: Long,
    val minConfirmations: Int?,
    val now: Long,
)
/** One payment of a request that pays a deal in several transactions. */
data class EvidenceProof(val locator: EventLocator, val proof: String?)

data class EvidenceRequest(
    val dealId: String,
    val encodedTerms: ByteArray,
    val reportKind: Int,
    val locator: EventLocator,
    val proof: String?,
    val reportHeight: Long,
    val currentHeight: Long,
    val now: Long,
    /**
     * Empty for a request with one payment, which is [locator] and [proof].
     * Otherwise the complete set of two or more payments, and [locator] and
     * [proof] repeat its first entry. Only connectors that say so accept a set.
     */
    val payments: List<EvidenceProof> = emptyList(),
)

sealed interface RegisterResult {
    data class Registered(val dealId: String) : RegisterResult
    data class Invalid(val field: String) : RegisterResult
    data object Conflict : RegisterResult
}

sealed interface AttestOutcome {
    data class Accepted(val stamp: PaymentStamp) : AttestOutcome
    data class Pending(val confirmations: Long, val required: Int) : AttestOutcome
    data class Rejected(val reason: String) : AttestOutcome
}

data class ConnectorHealth(val components: Map<String, Boolean>)

interface EvidenceConnector {
    val chainKey: String
    val wireChainId: Int
    suspend fun register(request: WatchRequest): RegisterResult
    suspend fun attest(request: EvidenceRequest): AttestOutcome
    suspend fun collect(request: EvidenceRequest): Evaluation
    suspend fun isCurrent(stamp: PaymentStamp): Boolean
    suspend fun checkReorgs()
    suspend fun health(): ConnectorHealth
}

class EvidenceConnectorRegistry(connectors: List<EvidenceConnector>) {
    private val byKey = connectors.associateBy(EvidenceConnector::chainKey)
    private val byWireId = connectors.associateBy(EvidenceConnector::wireChainId)

    init {
        require(byKey.size == connectors.size) { "duplicate evidence connector chainKey" }
        require(byWireId.size == connectors.size) { "duplicate evidence connector wireChainId" }
    }

    fun byChainKey(chainKey: String): EvidenceConnector = byKey[chainKey] ?: error("unsupported evidence connector $chainKey")
    fun byWireChainId(chainId: Int): EvidenceConnector = byWireId[chainId] ?: error("unsupported wire chain id $chainId")
    fun all(): List<EvidenceConnector> = byKey.values.toList()
}

class EvidenceCoordinator(
    private val registry: EvidenceConnectorRegistry,
    val watches: EvidenceWatchStore,
    private val disputeMinNanoErg: Long,
) {
    constructor(connectors: List<EvidenceConnector>, watches: EvidenceWatchStore, disputeMinNanoErg: Long) :
        this(EvidenceConnectorRegistry(connectors), watches, disputeMinNanoErg)

    suspend fun register(request: WatchRequest): RegisterResult = connector(request.encodedTerms, request.reportKind).register(request)

    suspend fun attest(request: EvidenceRequest): AttestOutcome = connector(request.encodedTerms, request.reportKind).attest(request)

    suspend fun collect(request: EvidenceRequest): Evaluation = connector(request.encodedTerms, request.reportKind).collect(request)

    suspend fun isCurrent(stamp: PaymentStamp): Boolean {
        val watch = watches.findByDigest(stamp.dealId, stamp.reportKind, stamp.eventDigest) ?: return false
        return registry.byChainKey(watch.chainId).isCurrent(stamp)
    }

    suspend fun requireCurrent(dealId: String, reportKind: Int, eventDigest: ByteArray) {
        val watch = watches.findByDigest(dealId, reportKind, eventDigest.toHex()) ?: error("payment evidence is not registered for this digest")
        val stamp = PaymentStamp("", "", dealId, reportKind, eventDigest.toHex(), "0", 0, "")
        require(registry.byChainKey(watch.chainId).isCurrent(stamp)) { "payment evidence is not current" }
    }

    suspend fun checkReorgs() = registry.all().forEach { it.checkReorgs() }
    suspend fun health(): Map<String, ConnectorHealth> = registry.all().associate { it.chainKey to it.health() }
    fun signedWatches(): List<EvidenceWatch> = watches.byStatus(null, EvidenceWatchStatus.SIGNED)

    private fun connector(encodedTerms: ByteArray, reportKind: Int): EvidenceConnector {
        val terms = p2pgate.rosen.offchain.RosenDealTerms.decode(encodedTerms, disputeMinNanoErg)
        val chainId = if (reportKind == 0) terms.sourceChain else terms.destinationChain
        return registry.byWireChainId(chainId)
    }
}

fun PaymentStamp.toPaymentRequest(watch: EvidenceWatch, reportHeight: Long, currentHeight: Long, now: Long) = PaymentRequest(
    dealId.hexToBytes(), reportKind, eventDigest.hexToBytes(), reportHeight, currentHeight, now,
    watch.locator?.transactionId ?: error("watch has no transaction"), watch.expiresAt,
    watch.boundPayments().drop(1).map { it.locator.transactionId },
)
