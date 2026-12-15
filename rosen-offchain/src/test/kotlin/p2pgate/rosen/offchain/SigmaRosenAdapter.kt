package p2pgate.rosen.offchain

import org.ergoplatform.ErgoBox
import org.ergoplatform.ErgoBoxCandidate
import p2pgate.contracts.SigmaBridge
import scala.Tuple2
import sigma.AvlTree
import sigma.GroupElement
import sigma.ast.ErgoTree
import sigma.ast.EvaluatedValue
import sigma.ast.SType

class SigmaRosenAdapter(
    private val trees: Map<String, ErgoTree>,
    private val avlTrees: Map<String, AvlTree>,
    private val groups: Map<String, GroupElement>,
) {
    fun box(model: RosenBox): ErgoBox = SigmaBridge.box(
        model.value,
        trees.getValue(model.scriptHash),
        SigmaBridge.tokens(model.tokens.map { Tuple2.apply(it.id.hexToBytes(), it.amount) }),
        SigmaBridge.regs(model.registers.map { Tuple2.apply(SigmaBridge.regId(it.key), value(it.value)) }),
        model.transactionId.modelBoxId(), 0, model.creationHeight,
    )

    fun candidate(model: RosenBox): ErgoBoxCandidate = SigmaBridge.candidate(
        model.value,
        trees.getValue(model.scriptHash),
        model.creationHeight,
        SigmaBridge.tokens(model.tokens.map { Tuple2.apply(it.id.hexToBytes(), it.amount) }),
        SigmaBridge.regs(model.registers.map { Tuple2.apply(SigmaBridge.regId(it.key), value(it.value)) }),
    )

    fun boxes(models: List<RosenBox>): List<ErgoBox> = models.map(::box)
    fun candidates(models: List<RosenBox>): List<ErgoBoxCandidate> = models.map(::candidate)

    fun vars(transaction: ChainTransaction, inputIndex: Int, longVars: Set<Int>, byteVars: Set<Int>): Map<Int, EvaluatedValue<out SType>> {
        val shared = transaction.context[0].orEmpty()
        val local = transaction.context[inputIndex].orEmpty()
        val scalar = (shared + local).mapValues { (index, bytes) ->
            when (index) {
                in longVars -> SigmaBridge.longConst(java.nio.ByteBuffer.wrap(bytes).long)
                in byteVars -> SigmaBridge.byteConst(bytes.first().toInt())
                else -> SigmaBridge.bytesConst(bytes)
            }
        }
        val lists = (transaction.signatureLists[0].orEmpty() + transaction.signatureLists[inputIndex].orEmpty()).mapValues { SigmaBridge.bytesCollConst(it.value) }
        return scalar + lists
    }

    private fun value(register: RegisterValue): EvaluatedValue<out SType> = when (register) {
        is BytesValue -> SigmaBridge.bytesConst(register.bytes)
        is LongValue -> SigmaBridge.longConst(register.value)
        is LongsValue -> SigmaBridge.longCollConst(register.values)
        is BytesListValue -> SigmaBridge.bytesCollConst(register.values)
        is TreeValue -> SigmaBridge.avlConst(avlTrees.getValue(register.encoded.toHex()))
        is GroupValue -> SigmaBridge.geConst(groups.getValue(register.compressed.toHex()))
    }
}

internal fun String.modelBoxId(): String = if (length == 64 && runCatching { hexToBytes() }.isSuccess) this else p2pgate.dealprotocol.Blake2b256.digest(encodeToByteArray()).toHex()
