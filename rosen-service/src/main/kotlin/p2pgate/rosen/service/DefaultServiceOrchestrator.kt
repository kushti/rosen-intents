package p2pgate.rosen.service

import p2pgate.rosen.evidence.Evaluation
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.EvidenceRequest
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.WatchRequest
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.trackedDeal

class DefaultServiceOrchestrator(
    private val store: ServiceStore,
    private val indexer: RosenIndexer,
    private val nostr: ServiceNostrWorker,
    private val evidence: EvidenceCoordinator,
    private val planner: ServiceActionPlanner,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) : ServiceOrchestrator {
    override suspend fun startCommit(deal: DealRecord): ServiceActionRecord? {
        if (indexer.trackedDeal(deal.dealId) != null) return store.actions(deal.dealId).firstOrNull { it.type == ServiceActionType.COMMIT }
        nostr.fanOutPreDeal(deal)
        return planner.commitReady(deal.dealId)
    }

    override suspend fun submitProof(deal: DealRecord, request: PaymentProofBody): ProofResponseBody {
        val currentHeight = indexer.snapshot().lastHeight.toLong()
        val reportHeight = currentHeight
        val registration = evidence.register(WatchRequest(
            deal.encodedTerms.hexToBytes(), request.address, request.reportKind, deal.expiresAt, null, clockSeconds(),
        ))
        when (registration) {
            is RegisterResult.Invalid -> return ProofResponseBody(deal.dealId, request.reportKind, "REJECTED:${registration.field}", 0)
            RegisterResult.Conflict -> return ProofResponseBody(deal.dealId, request.reportKind, "CONFLICT", 0)
            is RegisterResult.Registered -> Unit
        }
        val evaluation = evidence.collect(EvidenceRequest(
            deal.dealId, deal.encodedTerms.hexToBytes(), request.reportKind,
            EventLocator(request.transactionId, request.eventIndex), request.proof, reportHeight, currentHeight, clockSeconds(),
        ))
        when (evaluation) {
            is Evaluation.Rejected -> return ProofResponseBody(deal.dealId, request.reportKind, "REJECTED:${evaluation.reason}", 0)
            is Evaluation.Pending -> {
                nostr.fanOutPayment(deal, request, reportHeight, currentHeight)
                return ProofResponseBody(deal.dealId, request.reportKind, "CONFIRMING:${evaluation.confirmations}/${evaluation.required}", 0)
            }
            is Evaluation.Accepted -> {
                val digest = evaluation.eventDigest.toHex()
                nostr.fanOutPayment(deal, request, reportHeight, currentHeight)
                planner.paymentReady(deal.dealId, request.reportKind, digest, reportHeight)
                val quorum = store.paymentStamps(deal.dealId, request.reportKind, digest, reportHeight).size
                return ProofResponseBody(deal.dealId, request.reportKind, if (quorum >= 5) "QUORUM_READY" else "COLLECTING", quorum)
            }
        }
    }

    override suspend fun refreshEvidence() {
        evidence.checkReorgs()
        val currentHeight = indexer.snapshot().lastHeight.toLong()
        evidence.watches.byStatus(null, EvidenceWatchStatus.CONFIRMING, EvidenceWatchStatus.SIGNED).forEach { watch ->
            if (store.deal(watch.dealId) == null) return@forEach
            val locator = watch.locator ?: return@forEach
            when (val evaluation = evidence.collect(EvidenceRequest(
                watch.dealId, watch.encodedTerms, watch.reportKind, locator, watch.proof,
                currentHeight, currentHeight, clockSeconds(),
            ))) {
                is Evaluation.Accepted -> planner.paymentReady(watch.dealId, watch.reportKind, evaluation.eventDigest.toHex(), currentHeight)
                else -> Unit
            }
        }
    }

    override suspend fun evidenceHealth(): Map<String, Map<String, Boolean>> = evidence.health().mapValues { it.value.components }

    override suspend fun requestAction(deal: DealRecord, request: DealActionBody): ServiceActionRecord = planner.request(deal, request)
    override fun nextActions(deal: DealRecord): List<String> = planner.nextActions(deal)
}
