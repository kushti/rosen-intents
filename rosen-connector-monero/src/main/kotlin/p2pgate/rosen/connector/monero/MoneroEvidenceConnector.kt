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
    ) : this(
        wireChainId,
        RosenMoneroPipeline(indexer, MoneroWatchStoreAdapter(store), daemon, wallet, signer, network, defaultConfirmations, log),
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

    override suspend fun attest(request: EvidenceRequest): AttestOutcome = when (
        val outcome = pipeline.attest(
            request.dealId, request.locator.transactionId, request.proof.orEmpty(),
            request.reportHeight, request.currentHeight, request.now, request.reportKind,
        )
    ) {
        is RosenMoneroPipeline.AttestOutcome.Accepted -> AttestOutcome.Accepted(outcome.stamp)
        is RosenMoneroPipeline.AttestOutcome.Pending -> AttestOutcome.Pending(outcome.confirmations, outcome.required)
        is RosenMoneroPipeline.AttestOutcome.Rejected -> AttestOutcome.Rejected(outcome.reason)
    }

    override suspend fun collect(request: EvidenceRequest): Evaluation = when (
        val outcome = pipeline.collect(request.dealId, request.locator.transactionId, request.proof.orEmpty(), request.now, request.reportKind)
    ) {
        is RosenMoneroPipeline.CollectOutcome.Accepted -> Evaluation.Accepted(outcome.inclusionHeight, outcome.inclusionBlockHash, outcome.eventDigest.hexToBytes())
        is RosenMoneroPipeline.CollectOutcome.Pending -> Evaluation.Pending(null, null, outcome.confirmations, outcome.required)
        is RosenMoneroPipeline.CollectOutcome.Rejected -> Evaluation.Rejected(outcome.reason)
    }

    override suspend fun isCurrent(stamp: p2pgate.rosen.offchain.nostr.PaymentStamp): Boolean = pipeline.isCurrent(stamp)
    override suspend fun checkReorgs() = pipeline.checkReorgs()

    override suspend fun health(): ConnectorHealth = ConnectorHealth(mapOf(
        "moneroDaemon" to runCatching { daemon.getInfo() }.isSuccess,
        "moneroWallet" to runCatching { wallet.getHeight() }.isSuccess,
    ))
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
)
