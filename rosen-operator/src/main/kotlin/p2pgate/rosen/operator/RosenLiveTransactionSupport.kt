package p2pgate.rosen.operator

import java.nio.ByteBuffer
import java.math.BigInteger
import org.ergoplatform.appkit.ColdErgoClient
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*
import kotlinx.serialization.json.*
import sigma.ast.ErgoTree
import sigma.interpreter.ProverResult

object RosenLiveTransactionSupport {
    val minerFeeTree: ErgoTree = ErgoTree.fromHex("1005040004000e36100204a00b08cd0279be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798ea02d192a39a8cc7a701730073011001020402d19683030193a38cc7b2a57300000193c2b2a57301007473027303830108cdeeac93b1a57304")
    val minerFeeScriptHash: String = SigmaBridge.blake2b256(minerFeeTree.bytes()).toHex()

    fun minerFeeBox(transactionId: String, height: Int): RosenBox = RosenBox(
        "$transactionId:fee", minerFeeScriptHash, 1_000_000L, height, emptyList(), emptyMap(), transactionId,
    )

    fun signingRequest(
        transaction: ChainTransaction,
        types: Map<Int, RosenContextTypes>,
        adapter: RosenAppkitAdapter,
        trees: Map<String, ErgoTree>,
        changeAddress: Address,
        networkType: NetworkType,
    ): JsonObject {
        val builder = RosenAppkitTransactionBuilder(adapter, networkType, changeAddress.ergoAddress)
        val unsigned = builder.build(transaction, types)
        val unsignedJson = Json.parseToJsonElement(unsigned.toJson(true)).jsonObject
        val normalizedOutputs = unsignedJson.getValue("outputs").jsonArray.mapIndexed { outputIndex, element ->
            val tree = trees.getValue(transaction.outputs[outputIndex].scriptHash)
            JsonObject(element.jsonObject + mapOf("ergoTree" to JsonPrimitive(tree.bytes().toHex())))
        }
        val normalizedInputs = transaction.inputs.mapIndexed { inputIndex, input ->
            JsonObject(mapOf(
                "boxId" to JsonPrimitive(input.id),
                "extension" to contextExtension(transaction, inputIndex, types),
            ))
        }
        val normalizedTransaction = JsonObject(unsignedJson + mapOf(
            "inputs" to JsonArray(normalizedInputs),
            "outputs" to JsonArray(normalizedOutputs),
        ))
        return JsonObject(mapOf(
            "tx" to normalizedTransaction,
            "secrets" to JsonObject(mapOf("dlog" to JsonArray(emptyList()))),
        ))
    }

    fun signLocally(
        transaction: ChainTransaction,
        types: Map<Int, RosenContextTypes>,
        adapter: RosenAppkitAdapter,
        trees: Map<String, ErgoTree>,
        changeAddress: Address,
        networkType: NetworkType,
        secrets: List<BigInteger>,
    ): JsonObject {
        val builder = RosenAppkitTransactionBuilder(adapter, networkType, changeAddress.ergoAddress)
        transaction.inputs.forEach { input ->
            val appkitBox = adapter.box(input)
            require(appkitBox.id().toHex() == input.id) { "AppKit input id mismatch for ${input.id}: ${appkitBox.bytes().toHex()}" }
        }
        val unsigned = builder.build(transaction, types)
        val signed = ColdErgoClient(networkType, rosenColdParameters(networkType)).execute { context ->
            val prover = context.newProverBuilder()
            secrets.forEach { prover.withDLogSecret(it) }
            prover.build().sign(unsigned)
        }
        val signedJson = Json.parseToJsonElement(signed.toJson(true)).jsonObject
        val normalizedOutputs = signedJson.getValue("outputs").jsonArray.mapIndexed { outputIndex, element ->
            val tree = trees.getValue(transaction.outputs[outputIndex].scriptHash)
            JsonObject(element.jsonObject + mapOf("ergoTree" to JsonPrimitive(tree.bytes().toHex())))
        }
        val normalizedInputs = signedJson.getValue("inputs").jsonArray.mapIndexed { inputIndex, element ->
            JsonObject(element.jsonObject + mapOf("boxId" to JsonPrimitive(transaction.inputs[inputIndex].id)))
        }
        return JsonObject(signedJson + mapOf(
            "inputs" to JsonArray(normalizedInputs),
            "outputs" to JsonArray(normalizedOutputs),
        ))
    }

    fun verifyLocally(
        transaction: ChainTransaction,
        types: Map<Int, RosenContextTypes>,
        adapter: RosenAppkitAdapter,
        tree: ErgoTree,
        selfIndex: Int,
    ): String {
        val inputs = adapter.boxes(transaction.inputs)
        val dataInputs = adapter.boxes(transaction.dataInputs)
        val outputs = adapter.candidates(transaction.outputs)
        val extension = adapter.extendedInputs(transaction, types)[selfIndex].extension()
        val unsigned = SigmaBridge.unsignedTxWithExt(inputs, dataInputs, outputs, extension, selfIndex)
        val generator = SigmaBridge.groupElement(SigmaBridge.ecp(SigmaBridge.dlogRandom()))
        val preHeader = p2pgate.contracts.TestPreHeader(1_700_000_000_000L, transaction.height, generator)
        val context = SigmaBridge.contextWithPreHeader(
            preHeader,
            SigmaBridge.indexedSeq(inputs),
            SigmaBridge.indexedSeq(dataInputs),
            unsigned,
            selfIndex,
            extension,
            3,
        )
        val message = unsigned.messageToSign()
        val result = ProverResult(SigmaBridge.proverResultEmpty().proof(), extension)
        return if (SigmaBridge.verify(tree, context, result, message)) "OK" else SigmaBridge.verifyDetail(tree, context, result, message)
    }

    suspend fun outputBoxId(node: RosenErgoNode, transactionId: String, tokenId: String): String {
        val transaction = runCatching { node.getJson("/transactions/unconfirmed/byTransactionId/$transactionId").jsonObject }
            .getOrElse { node.getJson("/blockchain/transaction/byId/$transactionId").jsonObject }
        return transaction.getValue("outputs").jsonArray.first {
            it.jsonObject["assets"]?.jsonArray.orEmpty().any { token -> token.jsonObject["tokenId"]?.jsonPrimitive?.content == tokenId }
        }.jsonObject.getValue("boxId").jsonPrimitive.content
    }

    private fun contextExtension(transaction: ChainTransaction, inputIndex: Int, types: Map<Int, RosenContextTypes>): JsonObject {
        val inputTypes = types[inputIndex] ?: RosenContextTypes()
        val scalar = transaction.context[0].orEmpty() + transaction.context[inputIndex].orEmpty()
        val lists = transaction.signatureLists[0].orEmpty() + transaction.signatureLists[inputIndex].orEmpty()
        val fields = mutableMapOf<String, JsonElement>()
        scalar.forEach { (index, bytes) ->
            val value = when (index) {
                in inputTypes.longVariables -> SigmaBridge.longConst(ByteBuffer.wrap(bytes).long)
                in inputTypes.byteVariables -> SigmaBridge.byteConst(bytes.first().toInt())
                else -> SigmaBridge.bytesConst(bytes)
            }
            fields[index.toString()] = JsonPrimitive(SigmaBridge.serializeConstant(value).toHex())
        }
        lists.forEach { (index, values) ->
            fields[index.toString()] = JsonPrimitive(SigmaBridge.serializeConstant(SigmaBridge.bytesCollConst(values)).toHex())
        }
        return JsonObject(fields)
    }
}
