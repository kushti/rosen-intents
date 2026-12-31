package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenNodeChainGateway
import p2pgate.rosen.offchain.RosenToken
import p2pgate.rosen.offchain.toHex
import sigmastate.crypto.DLogProtocol

class ServiceTransactionSupportTest {
    private val fundingTreeHex = SigmaBridge.p2pkTree(DLogProtocol.DLogProverInput(serviceOwner).publicImage()).bytes().toHex()
    private val fundingScriptHash = SigmaBridge.blake2b256(SigmaBridge.p2pkTree(DLogProtocol.DLogProverInput(serviceOwner).publicImage()).bytes()).toHex()
    private val baseTx = ChainTransaction("tx", 100, emptyList(), emptyList(), emptyList())

    @Test
    fun `withFunding rejects dust change and accepts exact fee or valid change`() {
        val dustLow = box("01", 1_000_001L)
        val dustHigh = box("02", 1_999_999L)
        val exact = box("03", 1_000_000L)
        val withValidChange = box("04", 2_000_000L)
        val tokenized = box("05", 5_000_000L, tokens = listOf(RosenToken("aa".repeat(32), 1L)))

        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, dustLow, 1_000_000L) }
        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, dustHigh, 1_000_000L) }
        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, box("06", 999_999L), 1_000_000L) }
        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, tokenized, 1_000_000L) }
        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, withValidChange, 0L) }
        assertFailsWith<IllegalArgumentException> { ServiceTransactionSupport.withFunding(baseTx, withValidChange, 1_000_000L, 0L) }

        val exactTx = ServiceTransactionSupport.withFunding(baseTx, exact, 1_000_000L)
        assertEquals(1, exactTx.outputs.size)
        assertEquals(ServiceTransactionSupport.minerFeeScriptHash, exactTx.outputs.single().scriptHash)
        assertEquals(1_000_000L, exactTx.outputs.single().value)

        val changeTx = ServiceTransactionSupport.withFunding(baseTx, withValidChange, 1_000_000L)
        assertEquals(2, changeTx.outputs.size)
        assertEquals(1_000_000L, changeTx.outputs[0].value)
        assertEquals(1_000_000L, changeTx.outputs[1].value)
        assertEquals(fundingScriptHash, changeTx.outputs[1].scriptHash)
    }

    @Test
    fun `NodeServiceFundingProvider skips dust-change boxes and selects exact or sufficient boxes`() = runTest {
        val dust1 = nodeBoxJson("11".repeat(32), 1_000_001L)
        val dust2 = nodeBoxJson("22".repeat(32), 1_999_999L)
        val tokenized = nodeBoxJson("33".repeat(32), 5_000_000L, tokenId = "aa".repeat(32))
        val validChange = nodeBoxJson("44".repeat(32), 2_000_000L)
        val exactFee = nodeBoxJson("55".repeat(32), 1_000_000L)

        var payload = "[$dust1,$dust2,$tokenized,$validChange,$exactFee]"
        val client = HttpClient(MockEngine {
            respond(payload, headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        try {
            val node = RosenErgoNode("http://node", client)
            val provider = NodeServiceFundingProvider(node, RosenNodeChainGateway(node), "addr")

            val first = provider.fundingBox(1_000_000L, emptySet())
            assertEquals("44".repeat(32), first.id)
            assertEquals(2_000_000L, first.value)

            val second = provider.fundingBox(1_000_000L, setOf("44".repeat(32)))
            assertEquals("55".repeat(32), second.id)
            assertEquals(1_000_000L, second.value)

            payload = "[$dust1,$dust2,$tokenized]"
            assertFailsWith<IllegalStateException> { provider.fundingBox(1_000_000L, emptySet()) }
        } finally {
            client.close()
        }
    }

    private fun box(prefix: String, value: Long, tokens: List<RosenToken> = emptyList()) = RosenBox(
        prefix.repeat(32), fundingScriptHash, value, 90, tokens, emptyMap(),
    )

    private fun nodeBoxJson(boxId: String, value: Long, tokenId: String? = null): String {
        val assets = if (tokenId == null) "[]" else """[{"tokenId":"$tokenId","amount":1}]"""
        return """{"boxId":"$boxId","transactionId":"$boxId","value":$value,"ergoTree":"$fundingTreeHex","creationHeight":90,"assets":$assets,"additionalRegisters":{}}"""
    }
}
