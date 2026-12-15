package p2pgate.rosen.connector.ergo

import org.ergoplatform.appkit.Address
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

data class ErgoOutput(val index: Long, val propositionBytes: String, val value: ULong, val tokens: List<RosenToken>)
data class ErgoEvidenceTransaction(val outputs: List<ErgoOutput>, val blockHeight: Long?, val blockHash: String?)

interface ErgoEvidenceRpc {
    suspend fun transaction(txid: String): ErgoEvidenceTransaction?
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
}

class ErgoEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: ErgoEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
) : BaseEvidenceConnector("ergo", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray {
        val proposition = Address.create(address).ergoAddress.script().bytes()
        return ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, proposition, amount)
    }

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        val transaction = rpc.transaction(request.locator.transactionId) ?: return Evaluation.Rejected("tx_not_found")
        val output = transaction.outputs.firstOrNull { it.index == request.locator.eventIndex } ?: return Evaluation.Rejected("wrong_output")
        val proposition = Address.create(watch.address).ergoAddress.script().bytes().toHex()
        if (output.propositionBytes != proposition) return Evaluation.Rejected("wrong_recipient")
        val amount = if (watch.assetId.all { it == 0.toByte() }) output.value
        else output.tokens.firstOrNull { it.id == watch.assetId.toHex() }?.amount?.toULong() ?: 0uL
        if (amount != watch.amount) return Evaluation.Rejected("wrong_amount")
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

class RosenNodeEvidenceRpc(private val node: RosenErgoNode) : ErgoEvidenceRpc {
    override suspend fun transaction(txid: String): ErgoEvidenceTransaction? {
        val transaction = node.transactionById(txid) ?: return null
        val outputs = transaction["outputs"]?.jsonArray.orEmpty().mapIndexed { index, output ->
            val box = output.jsonObject
            ErgoOutput(
                index.toLong(), box.getValue("ergoTree").jsonPrimitive.content,
                box.getValue("value").jsonPrimitive.long.toULong(),
                box["assets"]?.jsonArray.orEmpty().map {
                    RosenToken(it.jsonObject.getValue("tokenId").jsonPrimitive.content, it.jsonObject.getValue("amount").jsonPrimitive.long)
                },
            )
        }
        return ErgoEvidenceTransaction(outputs, transaction["inclusionHeight"]?.jsonPrimitive?.long, transaction["blockId"]?.jsonPrimitive?.content)
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val id = node.headerIdAtHeight(height.toInt())
        return ChainBlockRef(height, id)
    }

    override suspend fun headHeight(): Long = node.fullHeight().toLong()
}
