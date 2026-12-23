package p2pgate.rosen.service

import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.nostr.PreDealStamp
import kotlinx.serialization.Serializable

@Serializable
data class ServiceCatalogResponse(
    val deploymentId: String,
    val nostrPublicKey: String,
    val relays: List<String>,
    val vaults: List<ServiceVaultCatalog>,
    val supportedChains: List<Int>,
    val supportedAssets: List<String>,
    val minimumPayoutAmount: String,
    val maximumDisputeNanoErg: String,
)

@Serializable
data class ServiceVaultCatalog(
    val vaultId: String,
    val ownerPublicKey: String,
    val certificate: String,
    val certificateExpiresAt: String,
    val attestationPoolId: String,
    val collateralAssetId: String,
    val availableCollateral: String,
    val operating: Boolean,
)

@Serializable
data class QuoteRequestBody(
    val sourceChain: Int,
    val sourceAsset: String,
    val sourceAddress: String,
    val sourceAmount: String,
    val destinationChain: Int,
    val destinationAsset: String,
    val receivingAddress: String,
    val backupRecipientHash: String,
    val backupRecipientTree: String = "",
)

@Serializable
data class QuoteOption(
    val quoteId: String,
    val vaultId: String,
    val sourceChain: Int,
    val sourceAsset: String,
    val sourceAmount: String,
    val destinationChain: Int,
    val destinationAsset: String,
    val minimumReceiveAmount: String,
    val sourcePoolId: String,
    val destinationPoolId: String,
    val payoutAmount: String,
    val maxDisputeNanoErg: String,
    val expiresAt: String,
    val collateralAssetId: String = "",
)

@Serializable
data class QuoteResponseBody(val quotes: List<QuoteOption>)
@Serializable
data class AcceptQuoteBody(val quoteId: String)
@Serializable
data class TermsSignatureResponseBody(
    val dealId: String,
    val encodedTerms: String,
    val serviceSignature: String,
    val expiresAt: String,
    val commitState: String,
)
@Serializable
data class PaymentProofBody(
    val dealId: String,
    val reportKind: Int,
    val address: String,
    val transactionId: String,
    val eventIndex: Long = 0,
    val proof: String? = null,
)
@Serializable
data class ProofResponseBody(val dealId: String, val reportKind: Int, val status: String, val quorum: Int, val required: Int = 5)
@Serializable
data class StatusRequestBody(val dealId: String)
@Serializable
data class DealActionBody(val action: String, val reportKind: Int? = null, val paidDigest: String? = null)
@Serializable
data class ServiceActionRequestBody(val dealId: String, val action: String, val reportKind: Int? = null, val paidDigest: String? = null)

@Serializable
data class DealStatusResponse(
    val dealId: String,
    val found: Boolean = true,
    val confirmedState: String,
    val commitHeight: Long? = null,
    val serviceDeadline: Long? = null,
    val dispute: String? = null,
    val preDealQuorum: Int = 0,
    val sourceQuorum: Int = 0,
    val destinationQuorum: Int = 0,
    val pendingActions: List<ServiceActionResponse> = emptyList(),
    val transactions: Map<String, String> = emptyMap(),
    val nextActions: List<String> = emptyList(),
)

@Serializable
data class DealCertificate(
    val deploymentId: String,
    val dealId: String,
    val traceId: String,
    val encodedTerms: String,
    val serviceSignature: String,
    val preDealStamps: List<PreDealStamp>,
    val commitTransactionId: String,
    val perDealNostrPublicKey: String,
    val perDealKeyCertificate: String,
    val sourceAddress: String,
    val serviceDepositAddress: String,
    val receivingAddress: String,
    val backupRecipientTree: String,
    val expiresAt: String,
    val vaultId: String = "",
)

@Serializable
data class ServiceActionResponse(
    val id: String,
    val dealId: String,
    val type: String,
    val state: String,
    val requestHash: String,
    val stateVersion: Int,
    val broadcastId: String? = null,
    val error: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class ServiceReadyResponse(val ready: Boolean, val reasons: List<String>)

@Serializable
data class ServiceStatusResponse(
    val deploymentId: String,
    val vaultCount: Int,
    val chainHeight: Int,
    val nodeHeight: Int,
    val databaseUp: Boolean,
    val relaysUp: Int,
    val relaysRequired: Int,
    val operatorCatalogs: Int,
    val activeDeals: Int,
    val activeActions: Int,
    val connectorHealth: Map<String, Map<String, Boolean>> = emptyMap(),
)

@Serializable
data class QuoteRecord(val request: QuoteRequestBody, val option: QuoteOption, val traceId: String, val sender: String)

@Serializable
data class DealRecord(
    val dealId: String,
    val quoteId: String,
    val traceId: String,
    val sender: String,
    val encodedTerms: String,
    val serviceSignature: String,
    val sourceAddress: String,
    val serviceDepositAddress: String,
    val receivingAddress: String,
    val perDealNostrSecret: String,
    val perDealKeyCertificate: String,
    val createdAt: Long,
    val expiresAt: Long,
    val backupRecipientTree: String = "",
)

data class StoredRequest(
    val identity: String,
    val sender: String,
    val requestId: String,
    val operation: String,
    val bodyHash: String,
    val response: ProtocolEnvelope,
)

data class PreDealStampRecord(val eventId: String, val stamp: PreDealStamp)
data class PaymentStampRecord(val eventId: String, val stamp: p2pgate.rosen.offchain.nostr.PaymentStamp)
data class OperatorCatalogRecord(val poolId: String, val operatorIndex: Int, val catalog: p2pgate.rosen.offchain.nostr.RosenCatalog)

enum class ServiceActionType {
    COMMIT,
    SOURCE_REPORT,
    OPEN_DISPUTE,
    FINALIZE_DISPUTE,
    SOURCE_DISPUTE_REPORT,
    SERVICE_MERGE,
    NO_DEAL_MERGE,
    USER_PAYOUT,
}

enum class ServiceOutboxState { PREPARED, APPROVED, SIGNED, BROADCAST, CONFIRMED, FAILED, REORGED, CANCELLED }

data class ServiceActionRecord(
    val id: String,
    val dealId: String,
    val type: ServiceActionType,
    val reportKind: Int? = null,
    val paidDigest: String? = null,
    val state: ServiceOutboxState,
    val transaction: ChainTransaction,
    val requestHash: String,
    val stateVersion: Int,
    val signedBytes: String? = null,
    val signedJson: String? = null,
    val broadcastId: String? = null,
    val error: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun response() = ServiceActionResponse(
        id, dealId, type.name, state.name, requestHash, stateVersion, broadcastId, error, createdAt, updatedAt,
    )
}

data class ServiceAuditRecord(val actor: String, val operation: String, val result: String, val success: Boolean, val recordedAt: Long)
