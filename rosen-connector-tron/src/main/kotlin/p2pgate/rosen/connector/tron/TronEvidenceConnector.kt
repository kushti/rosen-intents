package p2pgate.rosen.connector.tron

import java.math.BigInteger
import java.security.MessageDigest
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*

data class TronLog(val contractAddress: String, val recipient: String, val amount: ULong, val logIndex: Long)
data class TronTransaction(
    val success: Boolean,
    val nativeRecipient: String?,
    val nativeAmount: ULong?,
    val logs: List<TronLog>,
    val blockHeight: Long?,
    val blockHash: String?,
)

interface TronEvidenceRpc {
    suspend fun transaction(txid: String): TronTransaction?
    suspend fun blockAt(height: Long): ChainBlockRef?
    suspend fun headHeight(): Long
}

object TronAddress {
    private const val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    fun decode(address: String): ByteArray {
        require(address.isNotBlank())
        var value = BigInteger.ZERO
        address.forEach { character ->
            val digit = alphabet.indexOf(character)
            require(digit >= 0) { "invalid base58 character" }
            value = value.multiply(BigInteger.valueOf(58)).add(BigInteger.valueOf(digit.toLong()))
        }
        val raw = value.toByteArray()
        require(raw.size <= 25) { "invalid Tron address length" }
        val decoded = ByteArray(25)
        raw.copyInto(decoded, 25 - raw.size)
        require(decoded[0] == 0x41.toByte()) { "wrong Tron network prefix" }
        val payload = decoded.copyOfRange(0, 21)
        val checksum = decoded.copyOfRange(21, 25)
        val expected = sha256(sha256(payload)).copyOfRange(0, 4)
        require(checksum.contentEquals(expected)) { "invalid Tron address checksum" }
        return decoded
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}

class TronEvidenceConnector(
    wireChainId: Int,
    network: String,
    indexer: RosenIndexer,
    watches: EvidenceWatchStore,
    signer: RosenPaymentSigner,
    defaultConfirmations: Int,
    private val rpc: TronEvidenceRpc,
    private val nativeAssetId: ByteArray = ByteArray(32),
    private val tokenContracts: Map<String, String> = emptyMap(),
) : BaseEvidenceConnector("tron", wireChainId, network, indexer, watches, signer, defaultConfirmations) {
    override fun assetIdBytes(): ByteArray = nativeAssetId
    override fun supportsAsset(assetId: ByteArray): Boolean = super.supportsAsset(assetId) || tokenContracts.containsKey(assetId.toHex())

    override suspend fun prepareRecipient(address: String, fieldTag: Int, vaultId: ByteArray, nonce: Long, amount: Long): ByteArray =
        ChainRecipient.commitment(chainKey, wireChainId, fieldTag, vaultId, nonce, TronAddress.decode(address), amount)

    override suspend fun evaluate(request: EvidenceRequest, watch: EvidenceWatch): Evaluation {
        val transaction = rpc.transaction(request.locator.transactionId) ?: return Evaluation.Rejected("tx_not_found")
        if (!transaction.success) return Evaluation.Rejected("failed_receipt", terminal = true)
        val recipient = TronAddress.decode(watch.address).toHex()
        if (watch.assetId.all { it == 0.toByte() }) {
            if (request.locator.eventIndex != 0L) return Evaluation.Rejected("wrong_log_index")
            if (transaction.nativeRecipient != recipient) return Evaluation.Rejected("wrong_recipient")
            if (transaction.nativeAmount != watch.amount) return Evaluation.Rejected("wrong_amount")
        } else {
            val log = transaction.logs.firstOrNull { it.logIndex == request.locator.eventIndex } ?: return Evaluation.Rejected("wrong_log")
            val expectedContract = tokenContracts[watch.assetId.toHex()]?.let(TronAddress::decode)?.toHex() ?: return Evaluation.Rejected("asset")
            if (log.contractAddress != expectedContract) return Evaluation.Rejected("wrong_token")
            if (log.recipient != recipient.takeLast(40)) return Evaluation.Rejected("wrong_recipient")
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
}

private const val TRANSFER_TOPIC = "ddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef"

class TronHttpRpc(private val baseUrl: String, private val client: HttpClient) : TronEvidenceRpc {
    override suspend fun transaction(txid: String): TronTransaction? {
        val id = JsonObject(mapOf("value" to JsonPrimitive(txid)))
        val raw = post("wallet/gettransactionbyid", id)
        if (raw.isEmpty()) return null
        val info = post("wallet/gettransactioninfobyid", id)
        if (info.isEmpty()) return null
        val success = info["ret"]?.jsonArray.orEmpty().all { it.jsonObject["contractRet"]?.jsonPrimitive?.content == "SUCCESS" }
        val native = raw["raw_data"]?.jsonObject?.get("contract")?.jsonArray.orEmpty().mapNotNull { contract ->
            val body = contract.jsonObject["parameter"]?.jsonObject?.get("value")?.jsonObject ?: return@mapNotNull null
            if (contract.jsonObject["type"]?.jsonPrimitive?.content != "TransferContract") return@mapNotNull null
            body["to_address"]?.jsonPrimitive?.content to body["amount"]?.jsonPrimitive?.long?.toULong()
        }.firstOrNull()
        val logs = info["log"]?.jsonArray.orEmpty().mapIndexedNotNull { index, log ->
            val value = log.jsonObject
            val topics = value["topics"]?.jsonArray.orEmpty()
            if (topics.firstOrNull()?.jsonPrimitive?.content != TRANSFER_TOPIC) return@mapIndexedNotNull null
            val recipient = topics.getOrNull(2)?.jsonPrimitive?.content?.takeLast(40)
            TronLog(
                value.getValue("address").jsonPrimitive.content,
                recipient ?: "",
                BigInteger(value.getValue("data").jsonPrimitive.content.removePrefix("0x"), 16).toLong().toULong(),
                value["logIndex"]?.jsonPrimitive?.long ?: index.toLong(),
            )
        }
        return TronTransaction(success, native?.first, native?.second, logs, info["blockNumber"]?.jsonPrimitive?.long, info["blockHash"]?.jsonPrimitive?.content)
    }

    override suspend fun blockAt(height: Long): ChainBlockRef? {
        val block = post("wallet/getblockbyheight", JsonObject(mapOf("height" to JsonPrimitive(height))))
        if (block.isEmpty()) return null
        return ChainBlockRef(height, block.getValue("blockID").jsonPrimitive.content)
    }

    override suspend fun headHeight(): Long {
        val block = post("wallet/getnowblock", JsonObject(emptyMap()))
        return block.getValue("block_header").jsonObject.getValue("raw_data").jsonObject.getValue("number").jsonPrimitive.long
    }

    private suspend fun post(method: String, body: JsonObject): JsonObject {
        val response = client.post("${baseUrl.trimEnd('/')}/$method") {
            contentType(ContentType.Application.Json)
            setBody(body.toString())
        }
        val text = response.bodyAsText()
        return if (text.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(text).jsonObject
    }
}
