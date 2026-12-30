package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.EvidenceProof

/** `paymentSetOf`: the "payments" field of a payment request to an operator. */
class PaymentSetFieldTest {
    private fun body(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun item(n: Int) = """{"txid":"${"%02x".format(n).repeat(32)}","proof":"proof-$n"}"""
    private fun items(count: Int) = (1..count).joinToString(",") { item(it) }

    @Test
    fun `a body without payments is the one-payment form`() {
        assertEquals(emptyList(), paymentSetOf(body("""{"txid":"ab","proof":"p","reportKind":"0"}""")))
        assertEquals(emptyList(), paymentSetOf(body("{}")))
    }

    @Test
    fun `two to four payments are read in the order sent`() {
        (2..4).forEach { count ->
            val set = paymentSetOf(body("""{"reportKind":"0","payments":[${items(count)}]}"""))
            assertEquals((1..count).map { EvidenceProof(EventLocator("%02x".format(it).repeat(32)), "proof-$it") }, set)
            assertEquals(List(count) { 0L }, set?.map { it.locator.eventIndex })
        }
    }

    @Test
    fun `a set of another size is refused`() {
        listOf(0, 1, 5, 6).forEach { count -> assertNull(paymentSetOf(body("""{"payments":[${items(count)}]}""")), "$count payments") }
    }

    @Test
    fun `a set never comes with a field of the one-payment form`() {
        listOf("txid", "proof", "eventIndex", "proofChunkCount", "proofChunkIndex", "proofDigest").forEach { field ->
            assertNull(paymentSetOf(body("""{"$field":"1","payments":[${items(2)}]}""")), field)
        }
    }

    @Test
    fun `a malformed set is refused`() {
        listOf(
            """{"payments":null}""",
            """{"payments":"${"01".repeat(32)}"}""",
            """{"payments":{"txid":"01","proof":"p"}}""",
            """{"payments":[${item(1)},"${"02".repeat(32)}"]}""",
            """{"payments":[${item(1)},[${item(2)}]]}""",
            // An item with a field too many, a field too few, or a value that is not a string.
            """{"payments":[${item(1)},{"txid":"02","proof":"p","eventIndex":0}]}""",
            """{"payments":[${item(1)},{"txid":"02"}]}""",
            """{"payments":[${item(1)},{"proof":"p"}]}""",
            """{"payments":[${item(1)},{"txid":2,"proof":"p"}]}""",
            """{"payments":[${item(1)},{"txid":"02","proof":null}]}""",
            """{"payments":[${item(1)},{"txid":"02","proof":["p"]}]}""",
        ).forEach { text -> assertNull(paymentSetOf(body(text)), text) }
    }
}
