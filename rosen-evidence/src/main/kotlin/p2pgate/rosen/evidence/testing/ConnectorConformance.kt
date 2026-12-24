package p2pgate.rosen.evidence.testing

import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.PaymentStamp

fun conformanceTerms(
    chainId: Int,
    recipientCommitment: ByteArray,
    assetId: ByteArray = ByteArray(32),
    amount: Long = 100_000,
): RosenDealTerms = RosenDealTerms(
    vaultId = ByteArray(32) { 1 }, nonce = 0, sourceChain = chainId, sourceAsset = assetId,
    sourceAddress = ByteArray(32) { 2 }, serviceDepositAddress = recipientCommitment, backupRecipientHash = ByteArray(32) { 7 },
    sourceAmount = amount, destinationChain = chainId, destinationAsset = assetId, receivingAddress = recipientCommitment,
    minimumReceiveAmount = amount, signedAt = 100, sourcePoolId = ByteArray(32) { 3 }, destinationPoolId = ByteArray(32) { 3 },
    payoutAmount = 10_000, maxDisputeNanoErg = 2_000_000,
)

fun conformanceIndexer(terms: RosenDealTerms): RosenIndexer {
    val manifest = DeploymentManifest(
        deploymentId = ByteArray(32) { 4 }, poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal",
        disputeScriptHash = "dispute", permitScriptHash = "permit", actionScripts = emptyMap(),
        admitOperatorActionNft = "admit", sourceReportActionNft = "report",
        operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33),
        dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
        vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
        uiRecipientHash = ByteArray(32) { 8 },
    )
    val indexer = RosenIndexer(manifest)
    val deal = RosenBox(
        terms.dealId.toHex(), "deal", 5_000_000, 100, emptyList(),
        mapOf(
            4 to BytesValue(terms.dealId),
            6 to BytesListValue(listOf(terms.vaultId, terms.sourcePoolId, terms.destinationPoolId, terms.sourcePoolId, ByteArray(32) { 8 })),
            7 to LongsValue(listOf(0, 100_000, 800, 0, 1100, 2_000_000, 0)),
        ),
    )
    indexer.deals[deal.id] = TrackedDeal(deal)
    return indexer
}

class AcceptingSigner : RosenPaymentSigner {
    override fun attest(request: PaymentRequest): OperatorResult<PaymentStamp> = OperatorResult.Accepted(
        PaymentStamp(
            "04".repeat(32), "03".repeat(32), request.dealId.toHex(), request.reportKind,
            request.eventDigest.toHex(), request.reportHeight.toString(), 0, "00".repeat(65),
        ),
    )
}

class RecordingRejectingSigner : RosenPaymentSigner {
    var calls = 0
        private set

    override fun attest(request: PaymentRequest): OperatorResult<PaymentStamp> {
        calls++
        return OperatorResult.Rejected("read_only_collector")
    }
}

fun watchRequest(terms: RosenDealTerms, address: String, kind: Int = 0) = WatchRequest(
    terms.encode(), address, kind, expiresAt = 10_000, minConfirmations = 1, now = 100,
)

fun evidenceRequest(terms: RosenDealTerms, locator: EventLocator, kind: Int = 0) = EvidenceRequest(
    terms.dealId.toHex(), terms.encode(), kind, locator, proof = null,
    reportHeight = 1000, currentHeight = 1000, now = 200,
)
