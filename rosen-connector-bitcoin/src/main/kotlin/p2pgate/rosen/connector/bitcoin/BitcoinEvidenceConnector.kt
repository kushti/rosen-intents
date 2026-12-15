package p2pgate.rosen.connector.bitcoin

import java.math.BigDecimal
import io.ktor.client.HttpClient
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

data class BitcoinOutput(val index: Long, val scriptPubKey: String, val amountSatoshis: ULong)
data class BitcoinTransaction(val outputs: List<BitcoinOutput>, val blockHeight: Long?, val blockHash: String?)

interface BitcoinEvidenceRpc {
    suspend fun validateAddress(address: String): String?
    suspend fun transaction(txid: String): BitcoinTransaction?
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
}

class BitcoinEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: BitcoinEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
) : BaseEvidenceConnector("bitcoin", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray {
        val script = rpc.validateAddress(address) ?: throw IllegalArgumentException("invalid Bitcoin address")
        return ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, script.hexToBytes(), amount)
    }

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        val transaction = rpc.transaction(request.locator.transactionId) ?: return Evaluation.Rejected("tx_not_found")
        val output = transaction.outputs.firstOrNull { it.index == request.locator.eventIndex } ?: return Evaluation.Rejected("wrong_vout")
        val script = rpc.validateAddress(watch.address) ?: return Evaluation.Rejected("address")
        if (output.scriptPubKey != script) return Evaluation.Rejected("wrong_recipient")
        if (output.amountSatoshis != watch.amount) return Evaluation.Rejected("wrong_amount")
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
}

class BitcoinCoreRpc(url: String, client: HttpClient) : BitcoinEvidenceRpc {
    private val rpc = JsonRpcHttpClient(url, client)

    override suspend fun validateAddress(address: String): String? {
        val result = rpc.call("validateaddress", JsonArray(listOf(JsonPrimitive(address)))).jsonObject
        return if (result["isvalid"]?.jsonPrimitive?.boolean == true) result["scriptPubKey"]?.jsonPrimitive?.content else null
    }

    override suspend fun transaction(txid: String): BitcoinTransaction? {
        val result = rpc.call("getrawtransaction", JsonArray(listOf(JsonPrimitive(txid), JsonPrimitive(true)))).jsonObject
        val outputs = result["vout"]?.jsonArray.orEmpty().map { output ->
            val value = output.jsonObject
            BitcoinOutput(
                value.getValue("n").jsonPrimitive.long,
                value.getValue("scriptPubKey").jsonObject.getValue("hex").jsonPrimitive.content,
                BigDecimal(value.getValue("value").jsonPrimitive.content).movePointRight(8).longValueExact().toULong(),
            )
        }
        val blockHash = result["blockhash"]?.jsonPrimitive?.content
        val blockHeight = result["blockheight"]?.jsonPrimitive?.long ?: blockHash?.let {
            rpc.call("getblock", JsonArray(listOf(JsonPrimitive(it)))).jsonObject["height"]?.jsonPrimitive?.long
        }
        return BitcoinTransaction(outputs, blockHeight, blockHash)
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val hash = rpc.call("getblockhash", JsonArray(listOf(JsonPrimitive(height)))).jsonPrimitive.content
        val block = rpc.call("getblock", JsonArray(listOf(JsonPrimitive(hash)))).jsonObject
        return ChainBlockRef(block.getValue("height").jsonPrimitive.long, block.getValue("hash").jsonPrimitive.content)
    }

    override suspend fun headHeight(): Long = rpc.call("getblockchaininfo").jsonObject.getValue("blocks").jsonPrimitive.long
}
