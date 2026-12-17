package p2pgate.rosen.operator

import java.math.BigInteger
import java.nio.file.Path
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import org.junit.jupiter.api.io.TempDir
import p2pgate.monero.ProofMessage
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import sigmastate.crypto.DLogProtocol
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RosenRealDealDeployTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `real terms bind exact XMR and testUSD exchange fields`() {
        val vaultNft = "01".repeat(32)
        val poolNft = "02".repeat(32)
        val testUsd = "03".repeat(32)
        val userMonero = "9yR95nyHJ7j65ZHvJFUPGSJsxuTqm8vF6QaczWasJKquURhvDp4Cv7296qkaFgTa4ceGhLCefwMjeZxEjcbZakNhFkmrHTP"
        val serviceMonero = "9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"
        val userErgo = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(BigInteger.ONE).publicImage(), NetworkType.MAINNET).toString()
        val terms = realExchangeTerms(vaultNft, poolNft, testUsd, userMonero, serviceMonero, userErgo, "07".repeat(32), 123, 2_000_000)

        assertEquals(REAL_DEAL_XMR_PICONERO, terms.sourceAmount)
        assertEquals(REAL_DEAL_TESTUSD_RAW, terms.minimumReceiveAmount)
        assertEquals(REAL_DEAL_TESTUSD_RAW, terms.payoutAmount)
        assertEquals(1, terms.sourceChain)
        assertEquals(4, terms.destinationChain)
        assertTrue(terms.sourceAsset.all { it == 0.toByte() })
        assertEquals(testUsd, terms.destinationAsset.toHex())
        assertNotEquals(terms.sourceAddress.toHex(), terms.serviceDepositAddress.toHex())
        val expectedRecipient = ChainRecipient.commitment(
            "ergo", 4, 2, vaultNft.hexToBytes(), 0,
            Address.create(userErgo).ergoAddress.script().bytes(), REAL_DEAL_TESTUSD_RAW,
        )
        assertContentEquals(expectedRecipient, terms.receivingAddress)
        val decoded = RosenDealTerms.decode(terms.encode(), 1_000_000)
        assertEquals(terms.dealId.toHex(), decoded.dealId.toHex())
        assertContentEquals(terms.sourceAddress, decoded.sourceAddress)
        assertContentEquals(terms.serviceDepositAddress, decoded.serviceDepositAddress)
        assertContentEquals(terms.receivingAddress, decoded.receivingAddress)
    }

    @Test
    fun `journal recovery never submits a second payment transaction`() = runBlocking {
        val file = tempDir.resolve("basis-state.json").toFile()
        var submissions = 0
        val first = RealDealJournal(file).transactionId("sourcePaymentTransactionId") {
            submissions += 1
            "first-transaction"
        }
        val recovered = RealDealJournal(file)
        val second = recovered.transactionId("sourcePaymentTransactionId") {
            submissions += 1
            "second-transaction"
        }

        assertEquals("first-transaction", first)
        assertEquals(first, second)
        assertEquals(1, submissions)
        assertNull(recovered.optional("destinationPaymentTransactionId"))
        recovered.update("destinationPaymentOutputIndex", 3)
        assertEquals("3", RealDealJournal(file).required("destinationPaymentOutputIndex"))
    }

    @Test
    fun `wallet helpers send address transfer and proof RPC requests`() = runBlocking {
        val bodies = mutableListOf<kotlinx.serialization.json.JsonObject>()
        val client = HttpClient(MockEngine { request ->
            val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            bodies += body
            val result = when (body.getValue("method").jsonPrimitive.content) {
                "create_address" -> """{"address":"9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"}"""
                "transfer" -> """{"tx_hash":"${"ab".repeat(32)}"}"""
                "get_tx_proof" -> """{"signature":"InProofV2Test"}"""
                else -> error("unexpected RPC method $body")
            }
            respond("""{"jsonrpc":"2.0","id":"0","result":$result}""", headers = headersOf("Content-Type", ContentType.Application.Json.toString()))
        })
        try {
            val wallet = HttpMoneroWalletRpc("http://localhost", client)
            val address = wallet.createAddress()
            val txid = wallet.transfer(address, REAL_DEAL_XMR_PICONERO)
            val proof = wallet.getTxProof(txid, address, ProofMessage.proofMessage(ByteArray(32) { 4 }))

            assertEquals("ab".repeat(32), txid)
            assertEquals("InProofV2Test", proof)
            assertEquals(listOf("create_address", "transfer", "get_tx_proof"), bodies.map { it.getValue("method").jsonPrimitive.content })
            val transfer = bodies[1].getValue("params").jsonObject
            val destination = transfer.getValue("destinations").jsonArray.single().jsonObject
            assertEquals(REAL_DEAL_XMR_PICONERO, destination.getValue("amount").jsonPrimitive.long)
            assertEquals(address, destination.getValue("address").jsonPrimitive.content)
        } finally {
            client.close()
        }
    }
}
