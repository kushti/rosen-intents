package p2pgate.rosen.connector.firo

import java.math.BigDecimal
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import p2pgate.rosen.evidence.BaseEvidenceConnector
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.ChainEvent
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.ConnectorHealth
import p2pgate.rosen.evidence.Evaluation
import p2pgate.rosen.evidence.EvidenceRequest
import p2pgate.rosen.evidence.EvidenceWatch
import p2pgate.rosen.evidence.EvidenceWatchStore
import p2pgate.rosen.evidence.JsonRpcHttpClient
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.hexToBytes

data class FiroOutput(val index: Long, val scriptPubKey: String, val amountSatoshis: ULong)
data class FiroTransaction(
    val transactionId: String,
    val outputs: List<FiroOutput>,
    val blockHeight: Long?,
    val blockHash: String?,
    val chainLock: Boolean,
)

interface FiroEvidenceRpc {
    suspend fun validateAddress(address: String): String?
    suspend fun transaction(txid: String): FiroTransaction?
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
    suspend fun chainLocked(height: Long, hash: String): Boolean
}

class FiroEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: FiroEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
) : BaseEvidenceConnector("firo", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray {
        val script = rpc.validateAddress(address) ?: throw IllegalArgumentException("invalid transparent Firo address")
        return ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, script.hexToBytes(), amount)
    }

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        val transaction = rpc.transaction(request.locator.transactionId) ?: return Evaluation.Rejected("tx_not_found")
        if (transaction.transactionId != request.locator.transactionId) return Evaluation.Rejected("wrong_txid")
        val output = transaction.outputs.firstOrNull { it.index == request.locator.eventIndex } ?: return Evaluation.Rejected("wrong_vout")
        val script = rpc.validateAddress(watch.address) ?: return Evaluation.Rejected("address")
        if (output.scriptPubKey != script) return Evaluation.Rejected("wrong_recipient")
        if (output.amountSatoshis != watch.amount) return Evaluation.Rejected("wrong_amount")
        val height = transaction.blockHeight
        val hash = transaction.blockHash
        if (height == null || hash == null) return Evaluation.Pending(null, null, 0, watch.minConfirmations)
        val confirmations = rpc.headHeight() - height
        if (!transaction.chainLock && confirmations < watch.minConfirmations) {
            return Evaluation.Pending(height, hash, confirmations, watch.minConfirmations)
        }
        val digest = ChainEvent.eventId(ChainEvent.eventBytes(
            chainKey, wireChainId, network, watch.recipientCommitment, watch.assetId, watch.dealId.hexToBytes(),
            watch.amount, request.locator, height.toULong(),
        ))
        return Evaluation.Accepted(height, hash, digest)
    }

    override suspend fun currentBlock(height: Long): ChainBlockRef? = rpc.blockAt(height)
    override suspend fun headHeight(): Long = rpc.headHeight()

    override suspend fun currentEnough(watch: EvidenceWatch): Boolean {
        val height = watch.inclusionHeight ?: return false
        val hash = watch.inclusionBlockHash ?: return false
        return runCatching { rpc.chainLocked(height, hash) }.getOrDefault(false) || super.currentEnough(watch)
    }

    override suspend fun health(): ConnectorHealth = ConnectorHealth(mapOf(chainKey to runCatching { headHeight() }.isSuccess))
}

class FiroCoreRpc(
    url: String,
    client: HttpClient,
    authorization: String? = null,
) : FiroEvidenceRpc {
    private val rpc = JsonRpcHttpClient(url, client, authorization)

    override suspend fun validateAddress(address: String): String? {
        val result = rpc.call("validateaddress", JsonArray(listOf(JsonPrimitive(address)))).jsonObject
        if (result["isvalidSpark"]?.jsonPrimitive?.booleanOrNull == true) return null
        if (result["isvalid"]?.jsonPrimitive?.boolean != true) return null
        return result["scriptPubKey"]?.jsonPrimitive?.content?.takeIf { it.isNotEmpty() }
    }

    override suspend fun transaction(txid: String): FiroTransaction? {
        val result = runCatching {
            rpc.call("getrawtransaction", JsonArray(listOf(JsonPrimitive(txid), JsonPrimitive(true)))).jsonObject
        }.getOrElse { if (it is p2pgate.rosen.evidence.JsonRpcException) return null else throw it }
        val outputs = result["vout"]?.jsonArray.orEmpty().map { output ->
            val value = output.jsonObject
            FiroOutput(
                value.getValue("n").jsonPrimitive.long,
                value.getValue("scriptPubKey").jsonObject.getValue("hex").jsonPrimitive.content,
                BigDecimal(value.getValue("value").jsonPrimitive.content).movePointRight(8).longValueExact().toULong(),
            )
        }
        val blockHash = result["blockhash"]?.jsonPrimitive?.content
        val reportedHeight = result["height"]?.jsonPrimitive?.longOrNull ?: result["blockheight"]?.jsonPrimitive?.longOrNull
        val blockHeight = when {
            reportedHeight != null -> reportedHeight.takeIf { it >= 0 }
            blockHash != null -> rpc.call("getblock", JsonArray(listOf(JsonPrimitive(blockHash)))).jsonObject["height"]?.jsonPrimitive?.long
            else -> null
        }
        return FiroTransaction(
            result.getValue("txid").jsonPrimitive.content,
            outputs,
            blockHeight,
            blockHash?.takeIf { blockHeight != null },
            result["chainlock"]?.jsonPrimitive?.booleanOrNull == true && blockHeight != null,
        )
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val hash = rpc.call("getblockhash", JsonArray(listOf(JsonPrimitive(height)))).jsonPrimitive.content
        val block = rpc.call("getblock", JsonArray(listOf(JsonPrimitive(hash)))).jsonObject
        return ChainBlockRef(block.getValue("height").jsonPrimitive.long, block.getValue("hash").jsonPrimitive.content)
    }

    override suspend fun headHeight(): Long = rpc.call("getblockchaininfo").jsonObject.getValue("blocks").jsonPrimitive.long

    override suspend fun chainLocked(height: Long, hash: String): Boolean {
        val block = rpc.call("getblock", JsonArray(listOf(JsonPrimitive(hash)))).jsonObject
        return block.getValue("height").jsonPrimitive.long == height &&
            block.getValue("hash").jsonPrimitive.content == hash &&
            block["chainlock"]?.jsonPrimitive?.booleanOrNull == true
    }
}
