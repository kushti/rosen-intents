package p2pgate.rosen.offchain

import org.ergoplatform.DataInput
import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import org.ergoplatform.Input
import org.ergoplatform.UnsignedErgoLikeTransaction
import org.ergoplatform.sdk.ExtendedInputBox
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import scala.Tuple2
import sigma.AvlTree
import sigma.GroupElement
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType
import sigma.interpreter.ProverResult

/** Declares which context variables decode as Long or Byte instead of byte collections. */
data class RosenContextTypes(val longVariables: Set<Int> = emptySet(), val byteVariables: Set<Int> = emptySet())

/** Converts off-chain boxes and transactions into Ergo AppKit and sigma types. */
class RosenAppkitAdapter(
    private val trees: Map<String, ErgoTree>,
    private val avlTrees: Map<String, AvlTree>,
    private val groups: Map<String, GroupElement>,
    private val avlTreeResolver: (String, ByteArray) -> AvlTree = { _, encoded -> avlTrees.getValue(encoded.toHex()) },
    private val groupResolver: (ByteArray) -> GroupElement = { encoded -> groups.getValue(encoded.toHex()) },
) {
    fun box(model: RosenBox): ErgoBox = SigmaBridge.box(
        model.value,
        tree(model),
        tokens(model),
        registers(model),
        model.transactionId.ergoTransactionId(), (model.outputIndex ?: model.id.substringAfterLast(':').toIntOrNull() ?: 0).toShort(), model.creationHeight,
    )

    fun candidate(model: RosenBox): ErgoBoxCandidate = SigmaBridge.candidate(
        model.value,
        tree(model),
        model.creationHeight,
        tokens(model),
        registers(model),
    )

    private fun tokens(model: RosenBox) =
        SigmaBridge.tokens(model.tokens.map { Tuple2.apply(it.id.hexToBytes(), it.amount) })

    private fun registers(model: RosenBox) =
        SigmaBridge.regs(model.registers.map { Tuple2.apply(SigmaBridge.regId(it.key), value(model.scriptHash, it.value)) })

    fun boxes(models: List<RosenBox>): List<ErgoBox> = models.map(::box)
    fun candidates(models: List<RosenBox>): List<ErgoBoxCandidate> = models.map(::candidate)

    fun withAdditionalTrees(additionalTrees: Map<String, ErgoTree>): RosenAppkitAdapter =
        if (additionalTrees.isEmpty()) this else RosenAppkitAdapter(trees + additionalTrees, avlTrees, groups, avlTreeResolver, groupResolver)

    private fun tree(model: RosenBox): ErgoTree = trees[model.scriptHash]
        ?: error("missing ErgoTree for ${model.scriptHash} (${model.id})")

    fun unsignedTransaction(transaction: ChainTransaction, types: Map<Int, RosenContextTypes>): UnsignedErgoLikeTransaction {
        val inputs = boxes(transaction.inputs)
        val extended = inputs.mapIndexed { index, box -> ExtendedInputBox(box, contextExtension(transaction, index, types)) }
        val unsignedInputs = extended.map {
            Input.apply(it.box().id(), ProverResult(ByteArray(0), it.extension()))
        }
        val dataInputs = boxes(transaction.dataInputs).map { DataInput.apply(it.id()) }
        return UnsignedErgoLikeTransaction.apply(
            SigmaBridge.indexedSeq(unsignedInputs), SigmaBridge.indexedSeq(dataInputs), SigmaBridge.indexedSeq(candidates(transaction.outputs)),
        )
    }

    fun extendedInputs(transaction: ChainTransaction, types: Map<Int, RosenContextTypes>): List<ExtendedInputBox> =
        boxes(transaction.inputs).mapIndexed { index, box -> ExtendedInputBox(box, contextExtension(transaction, index, types)) }

    private fun contextExtension(transaction: ChainTransaction, inputIndex: Int, types: Map<Int, RosenContextTypes>) =
        SigmaBridge.contextExtension(vars(transaction, inputIndex, types[inputIndex] ?: RosenContextTypes()))

    internal fun vars(
        transaction: ChainTransaction,
        inputIndex: Int,
        types: RosenContextTypes,
    ): Map<Int, EvaluatedValue<out SType>> {
        val shared = transaction.context[0].orEmpty()
        val local = transaction.context[inputIndex].orEmpty()
        val scalar = (shared + local).mapValues { (index, bytes) ->
            when (index) {
                in types.longVariables -> SigmaBridge.longConst(java.nio.ByteBuffer.wrap(bytes).long)
                in types.byteVariables -> SigmaBridge.byteConst(bytes.first().toInt())
                else -> SigmaBridge.bytesConst(bytes)
            }
        }
        val lists = (transaction.signatureLists[0].orEmpty() + transaction.signatureLists[inputIndex].orEmpty()).mapValues {
            SigmaBridge.bytesCollConst(it.value)
        }
        return scalar + lists
    }

    internal fun vars(transaction: ChainTransaction, inputIndex: Int, longVars: Set<Int>, byteVars: Set<Int>) =
        vars(transaction, inputIndex, RosenContextTypes(longVars, byteVars))

    private fun value(scriptHash: String, register: RegisterValue): EvaluatedValue<out SType> = when (register) {
        is BytesValue -> SigmaBridge.bytesConst(register.bytes)
        is LongValue -> SigmaBridge.longConst(register.value)
        is LongsValue -> SigmaBridge.longCollConst(register.values)
        is BytesListValue -> SigmaBridge.bytesCollConst(register.values)
        is TreeValue -> SigmaBridge.avlConst(avlTreeResolver(scriptHash, register.encoded))
        is GroupValue -> SigmaBridge.geConst(groupResolver(register.compressed))
    }
}

internal fun String.ergoTransactionId(): String =
    if (length == 64 && runCatching { hexToBytes() }.isSuccess) this else Blake2b256.digest(encodeToByteArray()).toHex()
