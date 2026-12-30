package p2pgate.rosen.offchain

import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.*
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import sigma.Coll
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigma.serialization.ConstantSerializer
import sigma.serialization.SigmaSerializer

/** Ergo node gateway that converts blocks, boxes, and extensions into off-chain models. */
class RosenNodeChainGateway(val node: RosenErgoNode) : ErgoChainGateway {
    override suspend fun fullHeight(): Int = node.fullHeight()
    override suspend fun headerIdAt(height: Int): String = node.headerIdAtHeight(height)

    override suspend fun blockAt(height: Int): ChainBlock {
        val headerId = node.headerIdAtHeight(height)
        val parentId = node.headerById(headerId).getValue("parentId").jsonPrimitive.content
        val transactions = node.blockTransactions(headerId).getValue("transactions").jsonArray.map { transaction ->
            val tx = transaction.jsonObject
            val id = tx.getValue("id").jsonPrimitive.content
            val outputs = tx.getValue("outputs").jsonArray.map { parseBox(it.jsonObject, id) }
            val inputs = tx.getValue("inputs").jsonArray.map { input ->
                val boxId = input.jsonObject.getValue("boxId").jsonPrimitive.content
                parseBox(node.boxById(boxId), boxId)
            }
            val dataInputs = tx["dataInputs"]?.jsonArray.orEmpty().map { input ->
                val boxId = input.jsonObject["boxId"]?.jsonPrimitive?.content ?: input.jsonPrimitive.content
                parseBox(node.boxById(boxId), boxId)
            }
            val context = mutableMapOf<Int, Map<Int, ByteArray>>()
            val signatureLists = mutableMapOf<Int, Map<Int, List<ByteArray>>>()
            tx.getValue("inputs").jsonArray.forEachIndexed { index, input ->
                val extension = input.jsonObject["spendingProof"]?.jsonObject?.get("extension")?.jsonObject ?: return@forEachIndexed
                val scalars = mutableMapOf<Int, ByteArray>()
                val lists = mutableMapOf<Int, List<ByteArray>>()
                extension.forEach { (key, encoded) ->
                    val variable = key.toInt()
                    val raw = encoded.jsonPrimitive.content
                    val list = SigmaNodeParsing.byteList(raw)
                    if (list != null) lists[variable] = list else scalars[variable] = SigmaNodeParsing.scalar(raw)
                }
                if (scalars.isNotEmpty()) context[index] = scalars
                if (lists.isNotEmpty()) signatureLists[index] = lists
            }
            ChainTransaction(id, height, inputs, dataInputs, outputs, context, signatureLists)
        }
        return ChainBlock(headerId, parentId, height, transactions)
    }

    suspend fun fundingBox(address: String, minimumNanoErg: Long): RosenBox = node.unspentByAddress(address)
        .map { parseBox(it, it["transactionId"]?.jsonPrimitive?.content ?: "") }
        .firstOrNull { it.value >= minimumNanoErg && it.tokens.isEmpty() }
        ?: error("no suitable funding box with at least $minimumNanoErg nanoERG")

    fun parseBox(json: JsonObject, fallbackTransactionId: String): RosenBox {
        val id = json["boxId"]?.jsonPrimitive?.content ?: json["id"]?.jsonPrimitive?.content ?: error("box id is missing")
        val tree = json.getValue("ergoTree").jsonPrimitive.content.hexToBytes()
        val registers = json["additionalRegisters"]?.jsonObject.orEmpty().mapNotNull { (name, value) ->
            val index = name.removePrefix("R").toIntOrNull() ?: return@mapNotNull null
            index to SigmaNodeParsing.register(value.jsonPrimitive.content)
        }.toMap()
        val tokens = json["assets"]?.jsonArray.orEmpty().map { asset ->
            val token = asset.jsonObject
            RosenToken(token.getValue("tokenId").jsonPrimitive.content, token.getValue("amount").jsonPrimitive.long)
        }
        return RosenBox(
            id = id,
            scriptHash = Blake2b256.digest(tree).toHex(),
            value = json.getValue("value").jsonPrimitive.long,
            creationHeight = json.getValue("creationHeight").jsonPrimitive.int,
            tokens = tokens,
            registers = registers,
            transactionId = json["transactionId"]?.jsonPrimitive?.content ?: fallbackTransactionId,
            outputIndex = json["index"]?.jsonPrimitive?.int,
        )
    }
}

/**
 * Decodes serialized sigma constants into register values and context-extension bytes.
 * Other contracts use values of any type: one that cannot be decoded here keeps its serialized bytes.
 */
object SigmaNodeParsing {
    fun register(encoded: String): RegisterValue =
        runCatching { decodeRegister(encoded) }.getOrElse { BytesValue(encoded.hexToBytes()) }

    fun scalar(encoded: String): ByteArray = runCatching { decodeScalar(encoded) }.getOrElse { encoded.hexToBytes() }

    fun byteList(encoded: String): List<ByteArray>? = runCatching { decodeByteList(encoded) }.getOrNull()

    private fun decodeRegister(encoded: String): RegisterValue {
        val constant = constant(encoded)
        return when (val value = constant.value()) {
            is Long -> LongValue(value)
            is Int -> LongValue(value.toLong())
            is sigma.AvlTree -> TreeValue(SigmaBridge.avlDigest(value))
            is sigma.GroupElement -> GroupValue(bytes(value.encoded))
            is Coll<*> -> collection(value, encoded) ?: BytesValue(encoded.hexToBytes())
            else -> BytesValue(encoded.hexToBytes())
        }
    }

    private fun decodeScalar(encoded: String): ByteArray =
        when (val value = constant(encoded).value()) {
            is Byte -> byteArrayOf(value)
            is Long -> longBytes(value)
            is Coll<*> -> bytes(value)
            else -> encoded.hexToBytes()
        }

    private fun decodeByteList(encoded: String): List<ByteArray>? {
        val value = constant(encoded).value() as? Coll<*> ?: return null
        if (value.length() == 0) return null
        val nested = (0 until value.length()).map { value.apply(it) as? Coll<*> ?: return null }
        return nested.map(::bytes)
    }

    private fun collection(value: Coll<*>, encoded: String): RegisterValue? {
        if (value.length() == 0) return if (encoded.startsWith("1a")) BytesListValue(emptyList()) else BytesValue(ByteArray(0))
        val first = value.apply(0)
        return when (first) {
            is Byte -> BytesValue(bytes(value))
            is Long -> LongsValue((0 until value.length()).map { value.apply(it) as Long })
            is Coll<*> -> BytesListValue((0 until value.length()).map { bytes(value.apply(it) as Coll<*>) })
            else -> null
        }
    }

    private fun constant(encoded: String): EvaluatedValue<out SType> = SigmaBridge.deserializeConstant(encoded.hexToBytes())

    private fun bytes(value: Coll<*>): ByteArray = ByteArray(value.length()) { index -> value.apply(index) as Byte }
}
