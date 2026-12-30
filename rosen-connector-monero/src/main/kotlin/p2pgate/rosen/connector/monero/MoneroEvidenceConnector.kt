package p2pgate.rosen.connector.monero

import p2pgate.monero.Network
import p2pgate.monero.verifier.*
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import p2pgate.rosen.evidence.WatchRequest as EvidenceWatchRequest

class MoneroWatchStoreAdapter(
    private val store: EvidenceWatchStore,
    private val chainKey: String = "monero",
) : RosenWatchStore {
    override fun register(entry: RosenWatchEntry): RosenWatchEntry = store.register(entry.toEvidence(chainKey)).toMonero()

    override fun find(dealId: String): RosenWatchEntry? = store.findByDeal(dealId).sortedBy { it.reportKind }.firstOrNull()?.toMonero()
    override fun find(dealId: String, reportKind: Int): RosenWatchEntry? = store.find(chainKey, dealId, reportKind)?.toMonero()

    override fun update(entry: RosenWatchEntry) = store.update(entry.toEvidence(chainKey))

    override fun bind(entry: RosenWatchEntry): RosenBindResult = when (store.bind(entry.toEvidence(chainKey))) {
        EvidenceBindResult.Bound -> RosenBindResult.Bound
        EvidenceBindResult.AlreadyBound -> RosenBindResult.AlreadyBound
        EvidenceBindResult.LocatorTaken -> RosenBindResult.TxidTaken
        EvidenceBindResult.OutputKeyTaken -> RosenBindResult.OutputKeyTaken
    }

    override fun unbind(entry: RosenWatchEntry) = store.unbind(entry.toEvidence(chainKey))

    override fun transition(entry: RosenWatchEntry, status: RosenWatchStatus): Boolean =
        store.transition(entry.toEvidence(chainKey), EvidenceWatchStatus.valueOf(status.name))

    override fun dealForTxid(txid: String): String? = store.dealForLocator(chainKey, EventLocator(txid))

    override fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry> =
        store.byStatus(chainKey, *statuses.map { EvidenceWatchStatus.valueOf(it.name) }.toTypedArray()).map { it.toMonero() }
}

class MoneroEvidenceConnector(
    override val wireChainId: Int,
    private val pipeline: RosenMoneroPipeline,
    private val daemon: MoneroDaemonRpc,
    private val wallet: MoneroWalletRpc,
) : EvidenceConnector {
    override val chainKey: String = "monero"

    constructor(
        wireChainId: Int,
        indexer: RosenIndexer,
        store: EvidenceWatchStore,
        daemon: MoneroDaemonRpc,
        wallet: MoneroWalletRpc,
        signer: RosenPaymentSigner,
        network: Network,
        defaultConfirmations: Int,
        log: EventLog,
        paidOutputs: PaidOutputFinder = TxProofOutputs,
    ) : this(
        wireChainId,
        RosenMoneroPipeline(indexer, MoneroWatchStoreAdapter(store), daemon, wallet, signer, network, defaultConfirmations, log, paidOutputs),
        daemon,
        wallet,
    )

    override suspend fun register(request: EvidenceWatchRequest): RegisterResult = when (
        val result = pipeline.register(
            request.encodedTerms, request.address, request.reportKind, request.expiresAt, request.minConfirmations, request.now,
        )
    ) {
        is RosenMoneroPipeline.RegisterResult.Registered -> RegisterResult.Registered(result.dealId)
        is RosenMoneroPipeline.RegisterResult.Invalid -> RegisterResult.Invalid(result.field)
        RosenMoneroPipeline.RegisterResult.Conflict -> RegisterResult.Conflict
    }

    override suspend fun attest(request: EvidenceRequest): AttestOutcome {
        return when (
            val outcome = pipeline.attest(request.dealId, paymentsOf(request), request.reportHeight, request.currentHeight, request.now, request.reportKind)
        ) {
            is RosenMoneroPipeline.AttestOutcome.Accepted -> AttestOutcome.Accepted(outcome.stamp)
            is RosenMoneroPipeline.AttestOutcome.Pending -> AttestOutcome.Pending(outcome.confirmations, outcome.required)
            // Not final: the watch stays open, and a complete set can be sent until it expires.
            is RosenMoneroPipeline.AttestOutcome.Short -> AttestOutcome.Rejected(SHORT_REASON)
            is RosenMoneroPipeline.AttestOutcome.Rejected -> AttestOutcome.Rejected(outcome.reason)
        }
    }

    override suspend fun collect(request: EvidenceRequest): Evaluation {
        return when (val outcome = pipeline.collect(request.dealId, paymentsOf(request), request.now, request.reportKind)) {
            is RosenMoneroPipeline.CollectOutcome.Accepted -> Evaluation.Accepted(outcome.inclusionHeight, outcome.inclusionBlockHash, outcome.eventDigest.hexToBytes())
            is RosenMoneroPipeline.CollectOutcome.Pending -> Evaluation.Pending(null, null, outcome.confirmations, outcome.required)
            is RosenMoneroPipeline.CollectOutcome.Short -> Evaluation.Rejected(SHORT_REASON)
            is RosenMoneroPipeline.CollectOutcome.Rejected -> Evaluation.Rejected(outcome.reason)
        }
    }

    /** The request's payments: its single locator and proof, or its complete set. A Monero payment has no event index. */
    private fun paymentsOf(request: EvidenceRequest): List<MoneroPaymentProof> =
        request.payments.ifEmpty { listOf(EvidenceProof(request.locator, request.proof)) }
            .map { MoneroPaymentProof(it.locator.transactionId, it.proof.orEmpty()) }

    override suspend fun isCurrent(stamp: p2pgate.rosen.offchain.nostr.PaymentStamp): Boolean = pipeline.isCurrent(stamp)
    override suspend fun checkReorgs() = pipeline.checkReorgs()

    override suspend fun health(): ConnectorHealth = ConnectorHealth(mapOf(
        "moneroDaemon" to runCatching { daemon.getInfo() }.isSuccess,
        "moneroWallet" to runCatching { wallet.getHeight() }.isSuccess,
    ))

    private companion object {
        /** The reason a requester already gets for an underpaid deal. */
        const val SHORT_REASON = "wrong_amount"
    }
}

private fun RosenWatchEntry.toEvidence(chainKey: String) = EvidenceWatch(
    chainId = chainKey,
    dealId = dealId,
    encodedTerms = encodedTerms,
    address = address,
    recipientCommitment = ByteArray(0),
    assetId = ByteArray(0),
    reportKind = reportKind,
    amount = amountPiconero,
    expiresAt = expiresAt,
    minConfirmations = minConfirmations,
    status = EvidenceWatchStatus.valueOf(status.name),
    locator = txid?.let { EventLocator(it) },
    proof = proof,
    inclusionHeight = inclusionHeight,
    inclusionBlockHash = inclusionBlockHash,
    eventDigest = eventDigest,
    rejectReason = rejectReason,
    payments = payments.map { EvidencePayment(EventLocator(it.txid), it.proof, it.inclusionHeight, it.inclusionBlockHash, it.outputKeys, it.reservesOutputs) },
)

private fun EvidenceWatch.toMonero() = RosenWatchEntry(
    dealId = dealId,
    encodedTerms = encodedTerms,
    address = address,
    reportKind = reportKind,
    amountPiconero = amount,
    expiresAt = expiresAt,
    minConfirmations = minConfirmations,
    status = RosenWatchStatus.valueOf(status.name),
    txid = locator?.transactionId,
    proof = proof,
    inclusionHeight = inclusionHeight,
    inclusionBlockHash = inclusionBlockHash,
    eventDigest = eventDigest,
    rejectReason = rejectReason,
    payments = payments.map { RosenWatchPayment(it.locator.transactionId, it.proof.orEmpty(), it.inclusionHeight, it.inclusionBlockHash, it.outputKeys, it.reservesOutputs) },
)
