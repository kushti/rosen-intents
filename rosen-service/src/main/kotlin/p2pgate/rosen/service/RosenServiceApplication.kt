package p2pgate.rosen.service

import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.IdentityCertificates
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.trackedDeal

interface ServiceOrchestrator {
    suspend fun startCommit(deal: DealRecord): ServiceActionRecord?
    suspend fun submitProof(deal: DealRecord, request: PaymentProofBody): ProofResponseBody
    suspend fun refreshEvidence() {}
    suspend fun evidenceHealth(): Map<String, Map<String, Boolean>> = emptyMap()
    suspend fun requestAction(deal: DealRecord, request: DealActionBody): ServiceActionRecord
    fun nextActions(deal: DealRecord): List<String>
}

class ServiceRuntimeState(val relaysRequired: Int, requiredOperatorCatalogs: Int = 8) {
    @Volatile var requiredOperatorCatalogs = requiredOperatorCatalogs
    @Volatile var chainHeight = -1
    @Volatile var nodeHeight = -1
    @Volatile var databaseUp = true
    @Volatile var relaysUp = 0
    @Volatile var connectorHealth: Map<String, Map<String, Boolean>> = emptyMap()
}

class RosenServiceApplication(
    private val manifest: DeploymentManifest,
    private val network: String,
    private val configuredVaultIds: List<String>,
    private val sourcePoolId: String,
    private val destinationPoolId: String,
    private val ownerSecret: BigInteger,
    private val nostrSecret: BigInteger,
    private val relays: List<String>,
    private val store: ServiceStore,
    private val indexer: RosenIndexer,
    private val quotePolicy: StaticQuotePolicy,
    private val addressProvider: AddressProvider,
    private val orchestrator: ServiceOrchestrator,
    private val runtime: ServiceRuntimeState,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val random = SecureRandom()
    private val vaultMutexes = ConcurrentHashMap<String, Mutex>()
    private val ownerPublicKey = RosenSchnorr.publicKey(ownerSecret)

    init {
        require(configuredVaultIds.isNotEmpty() && configuredVaultIds.distinct().size == configuredVaultIds.size) {
            "configured vault ids must be unique and non-empty"
        }
    }

    fun catalog(): ServiceCatalogResponse {
        val now = clockSeconds()
        val expiry = now + CATALOG_LIFETIME
        return ServiceCatalogResponse(
            deploymentId = manifest.deploymentId.toHex(),
            nostrPublicKey = Bip340.publicKey(nostrSecret).toHex(),
            relays = relays,
            vaults = configuredVaultIds.map { vaultId ->
                val vault = vault(vaultId)
                ServiceVaultCatalog(
                    vaultId = vaultId,
                    ownerPublicKey = ownerPublicKey.toHex(),
                    certificate = IdentityCertificates.issueNostr(ownerSecret, manifest.deploymentId, Bip340.publicKey(nostrSecret), expiry).toHex(),
                    certificateExpiresAt = expiry.toString(),
                    attestationPoolId = vault.bytes(9).toHex(),
                    collateralAssetId = vault.token(1).id,
                    availableCollateral = vault.token(1).amount.toString(),
                    operating = operating(vault),
                )
            },
            supportedChains = quotePolicy.pairs.flatMap { listOf(it.sourceChain, it.destinationChain) }.distinct().sorted(),
            supportedAssets = quotePolicy.pairs.flatMap { listOf(it.sourceAsset, it.destinationAsset) }.distinct().sorted(),
            minimumPayoutAmount = manifest.minimumPayoutAmount.toString(),
            maximumDisputeNanoErg = (2 * manifest.disputeMinNanoErg).toString(),
        )
    }

    fun quote(sender: String, traceId: String, request: QuoteRequestBody): QuoteResponseBody {
        validateQuoteRequest(request)
        val now = clockSeconds()
        val options = configuredVaultIds.mapNotNull { vaultId ->
            val vault = vault(vaultId)
            val quoted = quotePolicy.quote(randomId(), request, vaultId, sourcePoolId, destinationPoolId, quotePolicy.expiresAt(now)) ?: return@mapNotNull null
            val option = quoted.copy(
                maxDisputeNanoErg = (2 * manifest.disputeMinNanoErg).toString(),
                collateralAssetId = vault.token(1).id,
            )
            if (operating(vault) && option.payoutAmount.toLong() >= manifest.minimumPayoutAmount && option.payoutAmount.toLong() < vault.token(1).amount) {
                store.putQuote(QuoteRecord(request, option, traceId, sender))
                option
            } else null
        }
        require(options.isNotEmpty()) { "unsupported_quote" }
        return QuoteResponseBody(options)
    }

    suspend fun acceptQuote(sender: String, body: AcceptQuoteBody): TermsSignatureResponseBody {
        val quote = store.quote(body.quoteId) ?: throw IllegalArgumentException("unknown_quote")
        require(quote.sender == sender) { "quote belongs to another sender" }
        val option = quote.option
        return vaultMutexes.computeIfAbsent(option.vaultId) { Mutex() }.withLock {
            store.listDeals().firstOrNull { it.quoteId == body.quoteId }?.let { existing ->
                orchestrator.startCommit(existing)
                return@withLock existing.response()
            }
            require(option.expiresAt.toLong() > clockSeconds()) { "quote expired" }
            val vault = vault(option.vaultId)
            require(operating(vault)) { "vault is not accepting commits" }
            val nonce = vault.long(6) + 1
            store.nonceDeal(option.vaultId, nonce)?.let { error("vault has an uncommitted signed deal") }
            val sourceAmount = option.sourceAmount.toLong()
            val minimumReceive = option.minimumReceiveAmount.toLong()
            val payout = option.payoutAmount.toLong()
            require(payout < vault.token(1).amount && vault.token(2).amount > 1) { "insufficient vault capacity" }
            val sourceAddress = addressProvider.commitment(option.sourceChain, 0, quote.request.sourceAddress, vault.token(0).id.hexToBytes(), nonce, sourceAmount)
            val depositAddress = addressProvider.depositAddress(option.sourceChain)
            val depositCommitment = addressProvider.commitment(option.sourceChain, 1, depositAddress, vault.token(0).id.hexToBytes(), nonce, sourceAmount)
            val receivingCommitment = addressProvider.commitment(
                option.destinationChain, 2, quote.request.receivingAddress, vault.token(0).id.hexToBytes(), nonce, minimumReceive,
            )
            // The quote's expiry limits when it can be accepted. The deal itself has to outlive payment, reports and disputes.
            val expiresAt = clockSeconds() + DEAL_LIFETIME
            val terms = RosenDealTerms(
                vault.token(0).id.hexToBytes(), nonce, option.sourceChain, option.sourceAsset.hexToBytes(), sourceAddress,
                depositCommitment, quote.request.backupRecipientHash.hexToBytes(), sourceAmount, option.destinationChain,
                option.destinationAsset.hexToBytes(), receivingCommitment, minimumReceive, clockSeconds(),
                option.sourcePoolId.hexToBytes(), option.destinationPoolId.hexToBytes(), payout, 2 * manifest.disputeMinNanoErg,
                manifest.minimumPayoutAmount,
            )
            terms.validatePolicy(manifest.disputeMinNanoErg)
            val signature = RosenSchnorr.sign(ownerSecret, RosenProtocol.serviceMessage(terms.encode()))
            val perDealSecret = BigInteger(1, ByteArray(32).also(random::nextBytes))
            val certificate = IdentityCertificates.issueDealKey(
                ownerSecret, manifest.deploymentId, terms.dealId, Bip340.publicKey(perDealSecret), expiresAt,
            )
            val record = DealRecord(
                terms.dealId.toHex(), option.quoteId, quote.traceId, sender, terms.encode().toHex(), signature.toHex(),
                quote.request.sourceAddress, depositAddress, quote.request.receivingAddress,
                perDealSecret.toString(16).padStart(64, '0'), certificate.toHex(), clockSeconds(), expiresAt, quote.request.backupRecipientTree,
            )
            when (store.putDealWithNonce(record, option.vaultId, nonce)) {
                NonceReservation.RESERVED, NonceReservation.ALREADY_RESERVED -> Unit
                NonceReservation.CONFLICT -> error("vault nonce conflict")
            }
            val action = orchestrator.startCommit(record)
            record.response(action)
        }
    }

    suspend fun submitProof(body: PaymentProofBody): ProofResponseBody {
        val deal = requiredDeal(body.dealId)
        require(indexer.trackedDeal(body.dealId) != null) { "commit is not confirmed" }
        require(body.reportKind == 0 || body.reportKind == 1) { "invalid report kind" }
        require(body.address == (if (body.reportKind == 0) deal.serviceDepositAddress else deal.receivingAddress)) { "address opening mismatch" }
        return orchestrator.submitProof(deal, body)
    }

    suspend fun requestAction(dealId: String, body: DealActionBody): ServiceActionRecord {
        val deal = requiredDeal(dealId)
        return orchestrator.requestAction(deal, body)
    }

    fun dealStatus(dealId: String): DealStatusResponse {
        val record = requiredDeal(dealId)
        val deal = indexer.trackedDeal(dealId)?.box
        val actions = store.actions(dealId)
        val dispute = indexer.disputes.values.firstOrNull { it.box.byteLists(7)[1].toHex() == dealId }?.box
        val confirmedState = when {
            deal != null && deal.longs(7)[3] == 0L -> "ACTIVE"
            deal != null && deal.longs(7)[3] == 1L -> "USER_PAID"
            actions.any { it.type == ServiceActionType.SERVICE_MERGE && it.state == ServiceOutboxState.CONFIRMED } -> "SETTLED"
            actions.any { it.type == ServiceActionType.NO_DEAL_MERGE && it.state == ServiceOutboxState.CONFIRMED } -> "REFUNDED"
            actions.any { it.type == ServiceActionType.USER_PAYOUT && it.state == ServiceOutboxState.CONFIRMED } -> "PAID_OUT"
            actions.any { it.type == ServiceActionType.COMMIT && it.state == ServiceOutboxState.CONFIRMED } -> "COMMITTING"
            else -> "SIGNED"
        }
        val pending = actions.filter { it.state !in terminalStates }.map(ServiceActionRecord::response)
        return DealStatusResponse(
            dealId = dealId,
            confirmedState = confirmedState,
            commitHeight = deal?.longs(7)?.get(2),
            serviceDeadline = deal?.longs(7)?.get(4),
            dispute = dispute?.let { "kind=${it.longs(6)[2]},result=${it.longs(6)[3]},deadline=${it.longs(6)[1]}" },
            preDealQuorum = store.preDealStamps(dealId).size,
            sourceQuorum = store.paymentStamps(dealId, 0).map { Triple(it.stamp.eventDigest, it.stamp.reportHeight, it.stamp.operatorIndex) }
                .groupBy { it.first to it.second }.maxOfOrNull { it.value.size } ?: 0,
            destinationQuorum = store.paymentStamps(dealId, 1).map { Triple(it.stamp.eventDigest, it.stamp.reportHeight, it.stamp.operatorIndex) }
                .groupBy { it.first to it.second }.maxOfOrNull { it.value.size } ?: 0,
            pendingActions = pending,
            transactions = actions.mapNotNull { action -> action.broadcastId?.let { action.type.name to it } }.toMap(),
            nextActions = orchestrator.nextActions(record),
        )
    }

    fun certificate(dealId: String): DealCertificate {
        val record = requiredDeal(dealId)
        require(indexer.trackedDeal(dealId) != null) { "commit is not confirmed" }
        val commit = store.actions(dealId).singleOrNull { it.type == ServiceActionType.COMMIT && it.state == ServiceOutboxState.CONFIRMED }
            ?: error("commit is not confirmed")
        val stamps = store.preDealStamps(dealId).map { it.stamp }
        require(stamps.size >= 5) { "pre-deal quorum is incomplete" }
        val perDealSecret = BigInteger(record.perDealNostrSecret, 16)
        return DealCertificate(
            manifest.deploymentId.toHex(), dealId, record.traceId, record.encodedTerms, record.serviceSignature, stamps,
            commit.broadcastId ?: error("commit transaction id is unavailable"), Bip340.publicKey(perDealSecret).toHex(),
            record.perDealKeyCertificate, record.sourceAddress, record.serviceDepositAddress, record.receivingAddress, record.backupRecipientTree, record.expiresAt.toString(),
            RosenDealTerms.decode(record.encodedTerms.hexToBytes(), manifest.disputeMinNanoErg, manifest.minimumPayoutAmount).vaultId.toHex(),
        )
    }

    fun action(id: String): ServiceActionResponse = (store.action(id) ?: throw IllegalArgumentException("unknown_action")).response()

    fun status(): ServiceStatusResponse = ServiceStatusResponse(
        manifest.deploymentId.toHex(), configuredVaultIds.size, runtime.chainHeight, runtime.nodeHeight, runtime.databaseUp,
        runtime.relaysUp, runtime.relaysRequired, store.operatorCatalogCount(clockSeconds()), store.listDeals().count { dealStatus(it.dealId).confirmedState in activeStates },
        store.actions().count { it.state !in terminalStates },
        runtime.connectorHealth,
    )

    private fun validateQuoteRequest(request: QuoteRequestBody) {
        require(request.sourceAddress.isNotBlank() && request.receivingAddress.isNotBlank()) { "address openings are required" }
        require(request.backupRecipientHash.length == 64) { "backupRecipientHash must be 32-byte hex" }
        request.backupRecipientHash.hexToBytes()
        require(request.backupRecipientTree.isNotBlank()) { "backupRecipientTree is required for user payout" }
        val backupTree = sigma.ast.ErgoTree.fromHex(request.backupRecipientTree)
        require(p2pgate.contracts.SigmaBridge.blake2b256(backupTree.bytes()).toHex() == request.backupRecipientHash) { "backup recipient tree hash mismatch" }
        require(request.sourceAsset.length == 64 && request.destinationAsset.length == 64) { "asset ids must be 32-byte hex" }
        request.sourceAsset.hexToBytes()
        request.destinationAsset.hexToBytes()
        require(request.sourceAmount.toLongOrNull()?.let { it > 0 } == true) { "sourceAmount must be positive" }
    }

    private fun vault(vaultId: String): p2pgate.rosen.offchain.RosenBox {
        require(vaultId in configuredVaultIds) { "vault is not configured" }
        return indexer.vaults[vaultId]?.box ?: error("untracked vault")
    }

    private fun operating(vault: p2pgate.rosen.offchain.RosenBox): Boolean {
        val attestationPoolId = vault.bytes(9).toHex()
        return vault.longs(8)[1] == 0L && commitGraceOpen(vault.long(7)) &&
            vault.group(4).contentEquals(ownerPublicKey) &&
            indexer.pools[sourcePoolId]?.formed == true && indexer.pools[destinationPoolId]?.formed == true &&
            indexer.pools[attestationPoolId]?.formed == true
    }

    private fun commitGraceOpen(announcedHeight: Long) = announcedHeight == 0L ||
        indexer.snapshot().lastHeight + 1L <= announcedHeight + manifest.timing.withdrawalCommitGrace
    private fun requiredDeal(dealId: String): DealRecord = store.deal(dealId) ?: throw IllegalArgumentException("unknown_deal")

    private fun DealRecord.response(action: ServiceActionRecord? = null) = TermsSignatureResponseBody(
        dealId, encodedTerms, serviceSignature, expiresAt.toString(), action?.state?.name ?: "ATTESTING",
    )

    private fun randomId(): String = Blake2b256.digest(ByteArray(32).also(random::nextBytes)).toHex()

    private companion object {
        const val CATALOG_LIFETIME = 86_400L
        const val DEAL_LIFETIME = 7 * 86_400L
        val terminalStates = setOf(ServiceOutboxState.CONFIRMED, ServiceOutboxState.REORGED, ServiceOutboxState.CANCELLED)
        val activeStates = setOf("SIGNED", "COMMITTING", "ACTIVE", "USER_PAID")
    }
}
