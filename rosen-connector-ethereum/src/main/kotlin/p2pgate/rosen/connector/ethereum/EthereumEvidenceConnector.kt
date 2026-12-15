package p2pgate.rosen.connector.ethereum

import java.math.BigInteger
import io.ktor.client.HttpClient
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

data class EthereumLog(val contractAddress: String, val recipient: String, val amount: ULong, val logIndex: Long)
data class EthereumTransaction(
    val success: Boolean,
    val nativeRecipient: String?,
    val nativeAmount: ULong?,
    val logs: List<EthereumLog>,
    val blockHeight: Long?,
    val blockHash: String?,
)

interface EthereumEvidenceRpc {
    suspend fun transaction(txid: String): EthereumTransaction?
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
    suspend fun networkChainId(): ULong
}

class EthereumEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: EthereumEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
    private val tokenContracts: Map<String, String> = emptyMap(),
) : BaseEvidenceConnector("ethereum", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId
    override fun supportsAsset(assetId: ByteArray): Boolean = super.supportsAsset(assetId) || tokenContracts.containsKey(assetId.toHex())

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray =
        ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, normalizeAddress(address).hexToBytes(), amount)

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        val transaction = rpc.transaction(request.locator.transactionId) ?: return Evaluation.Rejected("tx_not_found")
        if (!transaction.success) return Evaluation.Rejected("failed_receipt", terminal = true)
        val recipient = normalizeAddress(watch.address)
        if (watch.assetId.all { it == 0.toByte() }) {
            if (request.locator.eventIndex != 0L) return Evaluation.Rejected("wrong_log_index")
            if (transaction.nativeRecipient != recipient) return Evaluation.Rejected("wrong_recipient")
            if (transaction.nativeAmount != watch.amount) return Evaluation.Rejected("wrong_amount")
        } else {
            val log = transaction.logs.firstOrNull { it.logIndex == request.locator.eventIndex } ?: return Evaluation.Rejected("wrong_log")
            val expectedContract = tokenContracts[watch.assetId.toHex()]?.let(::normalizeAddress) ?: return Evaluation.Rejected("asset")
            if (log.contractAddress != expectedContract) return Evaluation.Rejected("wrong_token")
            if (log.recipient != recipient) return Evaluation.Rejected("wrong_recipient")
            if (log.amount != watch.amount) return Evaluation.Rejected("wrong_amount")
        }
        val height = transaction.blockHeight
        val hash = transaction.blockHash
        if (height == null || hash == null) return Evaluation.Pending(null, null, 0, watch.minConfirmations)
        val confirmations = rpc.headHeight() - height
        if (confirmations < watch.minConfirmations) return Evaluation.Pending(height, hash, confirmations, watch.minConfirmations)
        val digest = ChainEvent.eventId(ChainEvent.eventBytes(
            chainKey, wireChainId, network, watch.recipientCommitment, watch.assetId, watch.dealId.hexToBytes(),
            watch.amount, request.locator, height.toULong(),
        ))
        return Evaluation.Accepted(height, hash, digest)
    }

    override suspend fun currentBlock(height: Long): ChainBlockRef? = rpc.blockAt(height)
    override suspend fun headHeight(): Long = rpc.headHeight()
    override suspend fun health(): ConnectorHealth = ConnectorHealth(
        mapOf("ethereum" to (runCatching { rpc.networkChainId() == wireChainId.toULong() }.getOrDefault(false))),
    )

    private fun normalizeAddress(address: String): String {
        val normalized = address.removePrefix("0x").lowercase()
        require(normalized.length == 40 && normalized.all { it in '0'..'9' || it in 'a'..'f' }) { "invalid Ethereum address" }
        return normalized
    }
}

private const val TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

class EthereumHttpRpc(url: String, client: HttpClient) : EthereumEvidenceRpc {
    private val rpc = JsonRpcHttpClient(url, client)

    override suspend fun transaction(txid: String): EthereumTransaction? {
        val transaction = rpc.call("eth_getTransactionByHash", JsonArray(listOf(JsonPrimitive(txid))))
        if (transaction == JsonNull) return null
        val receipt = rpc.call("eth_getTransactionReceipt", JsonArray(listOf(JsonPrimitive(txid))))
        if (receipt == JsonNull) return null
        val tx = transaction.jsonObject
        val rcpt = receipt.jsonObject
        val native = tx["to"]?.jsonPrimitive?.content?.removePrefix("0x")?.lowercase() to tx["value"]?.jsonPrimitive?.content?.let { quantity(it) }
        val logs = rcpt["logs"]?.jsonArray.orEmpty().mapIndexedNotNull { index, log ->
            val value = log.jsonObject
            val topics = value["topics"]?.jsonArray.orEmpty()
            if (topics.firstOrNull()?.jsonPrimitive?.content != TRANSFER_TOPIC) return@mapIndexedNotNull null
            EthereumLog(
                value.getValue("address").jsonPrimitive.content.removePrefix("0x").lowercase(),
                topics.getOrNull(2)?.jsonPrimitive?.content?.takeLast(40)?.lowercase() ?: "",
                quantity(value.getValue("data").jsonPrimitive.content),
                value["logIndex"]?.jsonPrimitive?.content?.let(::quantity)?.toLong() ?: index.toLong(),
            )
        }
        return EthereumTransaction(
            rcpt["status"]?.jsonPrimitive?.content == "0x1",
            native.first, native.second, logs,
            tx["blockNumber"]?.jsonPrimitive?.content?.let(::quantity)?.toLong(),
            tx["blockHash"]?.jsonPrimitive?.content,
        )
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val block = rpc.call("eth_getBlockByNumber", JsonArray(listOf(JsonPrimitive("0x${height.toString(16)}"), JsonPrimitive(false)))).jsonObject
        return ChainBlockRef(height, block.getValue("hash").jsonPrimitive.content)
    }

    override suspend fun headHeight(): Long = rpc.call("eth_blockNumber").jsonPrimitive.content.let(::quantity).toLong()
    override suspend fun networkChainId(): ULong = rpc.call("eth_chainId").jsonPrimitive.content.let(::quantity)

    private fun quantity(value: String): ULong = BigInteger(value.removePrefix("0x"), 16).toLong().toULong()
}
