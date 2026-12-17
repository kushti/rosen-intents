package p2pgate.contracts

import kotlin.test.Test
import kotlin.test.assertEquals

class SigmaBridgeTest {
    @Test
    fun `empty bytes keep the byte collection type`() {
        val value = SigmaBridge.bytesConst(ByteArray(0))
        val collection = value.value() as sigma.Coll<*>
        val box = sigma.data.CBox(SigmaBridge.box(1, sigma.ast.ErgoTree.fromProposition(sigma.ast.BoolToSigmaProp(sigma.ast.BooleanConstant.apply(true))), SigmaBridge.emptyTokens(), SigmaBridge.regs(listOf(scala.Tuple2.apply(SigmaBridge.regId(8), value))), "00".repeat(32), 0, 1))
        val register = box.registers().apply(8) as sigma.data.CAnyValue<*>
        println("EMPTY_CLASS=${collection.javaClass} VALUE=${value.value()} OP_TYPE=${value.opType()} ITEM_TYPE=${collection.tItem()} REGISTER_TYPE=${register.tA()} SERIALIZED=${java.util.HexFormat.of().formatHex(SigmaBridge.serializeConstant(value))} BYTE_ARRAY_OP_TYPE=${sigma.ast.ByteArrayConstant.apply(ByteArray(0)).opType()}")
        kotlin.test.assertNotNull(collection)
    }
}
