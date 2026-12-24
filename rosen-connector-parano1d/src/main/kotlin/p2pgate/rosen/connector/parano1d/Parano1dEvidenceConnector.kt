package p2pgate.rosen.connector.parano1d

import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import p2pgate.rosen.evidence.BaseEvidenceConnector
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.ChainEvent
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.Evaluation
import p2pgate.rosen.evidence.EvidenceRequest
import p2pgate.rosen.evidence.EvidenceWatch
import p2pgate.rosen.evidence.EvidenceWatchStore
import p2pgate.rosen.evidence.JsonRpcException
import p2pgate.rosen.evidence.JsonRpcHttpClient
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.hexToBytes

data class Parano1dAddress(val canonical: String, val owner: ByteArray)
data class Parano1dOutput(val owner: String, val amountMicroNoid: ULong)
data class Parano1dReceiptSummary(
    val transactionId: String,
    val claimedHeight: Long,
    val outputs: List<Parano1dOutput>,
)
data class Parano1dReceipt(
    val merkleValid: Boolean,
    val canonical: Boolean,
    val confirmed: Boolean,
    val summary: Parano1dReceiptSummary?,
)

interface Parano1dEvidenceRpc {
    suspend fun validateAddress(address: String): Parano1dAddress?
    suspend fun verifyReceipt(receiptHex: String): Parano1dReceipt
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
}

interface Parano1dWalletRpc {
    suspend fun nextAddress(): String
}

class Parano1dEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: Parano1dEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
) : BaseEvidenceConnector("parano1d", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray {
        val validated = rpc.validateAddress(address) ?: throw IllegalArgumentException("invalid Parano1d address")
        require(address == validated.canonical) { "non-canonical Parano1d address" }
        return ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, validated.owner, amount)
    }

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        if (request.locator.eventIndex != 0L) return Evaluation.Rejected("wrong_event_index")
        val proof = request.proof ?: return Evaluation.Rejected("proof_required")
        if (proof.length > MAX_RECEIPT_HEX_LENGTH) return Evaluation.Rejected("oversized_proof")
        if (proof.isEmpty() || proof.length % 2 != 0 || runCatching { proof.hexToBytes() }.isFailure) {
            return Evaluation.Rejected("bad_proof")
        }
        val receipt = try {
            rpc.verifyReceipt(proof)
        } catch (error: JsonRpcException) {
            return Evaluation.Rejected("invalid_receipt")
        }
        if (!receipt.merkleValid) return Evaluation.Rejected("invalid_merkle")
        if (!receipt.canonical) return Evaluation.Rejected("noncanonical_receipt")
        if (!receipt.confirmed) return Evaluation.Rejected("unconfirmed_receipt")
        val summary = receipt.summary ?: return Evaluation.Rejected("missing_summary")
        if (summary.transactionId != request.locator.transactionId) return Evaluation.Rejected("wrong_txid")
        val recipient = rpc.validateAddress(watch.address) ?: return Evaluation.Rejected("address")
        val outputs = summary.outputs.filter { it.owner == recipient.canonical }
        if (outputs.isEmpty()) return Evaluation.Rejected("wrong_recipient")
        if (outputs.size != 1) return Evaluation.Rejected("duplicate_recipient")
        if (outputs.single().amountMicroNoid != watch.amount) return Evaluation.Rejected("wrong_amount")
        val height = summary.claimedHeight
        val block = rpc.blockAt(height) ?: return Evaluation.Rejected("header_unavailable")
        val required = requiredConfirmations(watch)
        val confirmations = rpc.headHeight() - height + 1
        if (confirmations < required) return Evaluation.Pending(height, block.hash, confirmations, required)
        val digest = ChainEvent.eventId(ChainEvent.eventBytes(
            chainKey, wireChainId, network, watch.recipientCommitment, watch.assetId, watch.dealId.hexToBytes(),
            watch.amount, request.locator, height.toULong(),
        ))
        return Evaluation.Accepted(height, block.hash, digest)
    }

    override suspend fun currentBlock(height: Long): ChainBlockRef? = rpc.blockAt(height)
    override suspend fun headHeight(): Long = rpc.headHeight()

    override suspend fun currentEnough(watch: EvidenceWatch): Boolean {
        val height = watch.inclusionHeight ?: return false
        return headHeight() - height + 1 >= requiredConfirmations(watch)
    }

    private fun requiredConfirmations(watch: EvidenceWatch): Int = maxOf(MIN_FINAL_BLOCKS, watch.minConfirmations)

    private companion object {
        const val MIN_FINAL_BLOCKS = 18
        const val MAX_RECEIPT_HEX_LENGTH = 128 * 1024 * 2
    }
}

class Parano1dCoreRpc(
    url: String,
    client: HttpClient,
    authorization: String? = null,
) : Parano1dEvidenceRpc, Parano1dWalletRpc {
    private val rpc = JsonRpcHttpClient(url, client, authorization)

    override suspend fun validateAddress(address: String): Parano1dAddress? {
        val result = rpc.call("paranoid_validateAddress", JsonArray(listOf(JsonPrimitive(address)))).jsonObject
        if (result["valid"]?.jsonPrimitive?.booleanOrNull != true) return null
        val canonical = result["bech32"]?.jsonPrimitive?.content ?: return null
        val hex = result["hex"]?.jsonPrimitive?.content ?: return null
        val owner = runCatching { hex.hexToBytes() }.getOrNull()?.takeIf { it.size == 32 } ?: return null
        return Parano1dAddress(canonical, owner)
    }

    override suspend fun verifyReceipt(receiptHex: String): Parano1dReceipt {
        val result = rpc.call("paranoid_verifyReceipt", JsonArray(listOf(JsonPrimitive(receiptHex)))).jsonObject
        val summary = result["authenticated_summary"]?.takeIf { it != JsonNull }?.jsonObject?.let { value ->
            Parano1dReceiptSummary(
                value.getValue("txid").jsonPrimitive.content,
                value.getValue("claimed_height").jsonPrimitive.long,
                value["outputs"]?.jsonArray.orEmpty().map { output ->
                    val entry = output.jsonObject
                    Parano1dOutput(
                        entry.getValue("owner").jsonPrimitive.content,
                        entry.getValue("amount_micronoid").jsonPrimitive.long.toULong(),
                    )
                },
            )
        }
        return Parano1dReceipt(
            result["merkle_valid"]?.jsonPrimitive?.booleanOrNull == true,
            result["canonical"]?.jsonPrimitive?.booleanOrNull == true,
            result["confirmed"]?.jsonPrimitive?.booleanOrNull == true,
            summary,
        )
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val result = rpc.call("paranoid_getBlockHeader", JsonArray(listOf(JsonPrimitive(height))))
        if (result == JsonNull) return null
        val header = result.jsonObject
        return ChainBlockRef(header.getValue("height").jsonPrimitive.long, header.getValue("hash").jsonPrimitive.content)
    }

    override suspend fun headHeight(): Long =
        rpc.call("paranoid_getChainInfo").jsonObject.getValue("height").jsonPrimitive.long

    override suspend fun nextAddress(): String =
        rpc.call("paranoid_walletNextAddress").jsonObject.getValue("address").jsonPrimitive.content
}
