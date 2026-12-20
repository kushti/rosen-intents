package p2pgate.rosen.operator

import java.math.BigInteger
import java.nio.ByteBuffer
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
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenMonero
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
    fun `Ethereum USDT non-payment terms bind token contract amount and recipients`() {
        val vaultNft = "01".repeat(32)
        val poolNft = "02".repeat(32)
        val userErgo = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(BigInteger.ONE).publicImage(), NetworkType.MAINNET).toString()
        val terms = ethereumUsdtNonpaymentTerms(vaultNft, poolNft, "03".repeat(32), userErgo, "07".repeat(32), 123, 2_000_000)

        assertEquals(6, terms.sourceChain)
        assertEquals(ETHEREUM_USDT_ASSET_ID, terms.sourceAsset.toHex())
        assertEquals(ETHEREUM_USDT_RAW, terms.sourceAmount)
        assertEquals(USDT_NONPAYMENT_TESTUSD_RAW, terms.minimumReceiveAmount)
        assertEquals(USDT_NONPAYMENT_TESTUSD_RAW, terms.payoutAmount)
        assertEquals(0, terms.nonce)
        val expectedSource = ChainRecipient.commitment(
            "ethereum", 6, 0, vaultNft.hexToBytes(), 0, USDT_NONPAYMENT_USER_ETHEREUM.hexToBytes(), ETHEREUM_USDT_RAW,
        )
        val expectedDeposit = ChainRecipient.commitment(
            "ethereum", 6, 1, vaultNft.hexToBytes(), 0, USDT_NONPAYMENT_SERVICE_ETHEREUM.hexToBytes(), ETHEREUM_USDT_RAW,
        )
        assertContentEquals(expectedSource, terms.sourceAddress)
        assertContentEquals(expectedDeposit, terms.serviceDepositAddress)
        val decoded = RosenDealTerms.decode(terms.encode(), 1_000_000)
        assertEquals(terms.dealId.toHex(), decoded.dealId.toHex())
        assertContentEquals(terms.receivingAddress, decoded.receivingAddress)
    }

    @Test
    fun `reverse terms bind Ergo source payment and unpaid Monero destination`() {
        val vaultNft = "01".repeat(32)
        val poolNft = "02".repeat(32)
        val testUsd = "03".repeat(32)
        val userMonero = "9yR95nyHJ7j65ZHvJFUPGSJsxuTqm8vF6QaczWasJKquURhvDp4Cv7296qkaFgTa4ceGhLCefwMjeZxEjcbZakNhFkmrHTP"
        val userErgo = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(BigInteger.ONE).publicImage(), NetworkType.MAINNET).toString()
        val serviceErgo = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(BigInteger.TWO).publicImage(), NetworkType.MAINNET).toString()
        val terms = reverseNonpaymentTerms(vaultNft, poolNft, testUsd, userMonero, userErgo, serviceErgo, "07".repeat(32), 1, 123, 2_000_000)

        assertEquals(4, terms.sourceChain)
        assertEquals(1, terms.destinationChain)
        assertEquals(REVERSE_TESTUSD_RAW, terms.sourceAmount)
        assertEquals(REVERSE_XMR_PICONERO, terms.minimumReceiveAmount)
        assertEquals(REVERSE_TESTUSD_RAW, terms.payoutAmount)
        assertEquals(REVERSE_TESTUSD_RAW - 27, REVERSE_BACKUP_TESTUSD_RAW)
        assertEquals(testUsd, terms.sourceAsset.toHex())
        assertTrue(terms.destinationAsset.all { it == 0.toByte() })
        val serviceScript = Address.create(serviceErgo).ergoAddress.script().bytes()
        val expectedDeposit = ChainRecipient.commitment("ergo", 4, 1, vaultNft.hexToBytes(), 1, serviceScript, REVERSE_TESTUSD_RAW)
        assertContentEquals(expectedDeposit, terms.serviceDepositAddress)
        val monero = p2pgate.monero.MoneroAddress.decodeAddress(userMonero)
        val expectedReceiving = RosenMonero.addressCommitment(monero, RosenMonero.AddressField.RECEIVING, vaultNft.hexToBytes(), 1, REVERSE_XMR_PICONERO)
        assertContentEquals(expectedReceiving, terms.receivingAddress)
        assertEquals(terms.dealId.toHex(), RosenDealTerms.decode(terms.encode(), 1_000_000, REVERSE_TESTUSD_RAW).dealId.toHex())
        val helper = SigmaBridge.avlEmptyInsertOnly()
        val initialDigest = SigmaBridge.avlDigest(helper.tree())
        val key = ByteBuffer.allocate(8).putLong(terms.nonce + 1).array()
        helper.insert(key, terms.dealId)
        val proof = helper.proof()
        val updatedTree = SigmaBridge.avlDigest(helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())))
        val verifier = SigmaBridge.avlVerifier(initialDigest, proof, 8, -1)
        assertTrue(SigmaBridge.avlInsert(verifier, key, terms.dealId))
        assertContentEquals(updatedTree, SigmaBridge.avlVerifierDigest(verifier))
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
    fun `journal preserves concurrent stage updates`() = runBlocking {
        val file = tempDir.resolve("parallel-state.json").toFile()
        val journal = RealDealJournal(file)
        (0 until 32).map { index ->
            async { journal.update("stage-$index", "transaction-$index") }
        }.awaitAll()

        val recovered = RealDealJournal(file)
        (0 until 32).forEach { index ->
            assertEquals("transaction-$index", recovered.optional("stage-$index"))
        }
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
