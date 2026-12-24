package p2pgate.rosen.connector.parano1d

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import p2pgate.rosen.evidence.AttestOutcome
import p2pgate.rosen.evidence.ChainEvent
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.testing.AcceptingSigner
import p2pgate.rosen.evidence.testing.conformanceIndexer
import p2pgate.rosen.evidence.testing.conformanceTerms
import p2pgate.rosen.evidence.testing.evidenceRequest
import p2pgate.rosen.evidence.testing.watchRequest
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class Parano1dLiveRpcTest {
    @Test
    fun `real node receipt passes connector and negative evidence checks`() = runTest {
        assumeTrue(System.getProperty("rosen.liveParano1d") == "true" || System.getenv("ROSEN_LIVE_PARANO1D") == "true")
        val url = System.getenv("PARANO1D_RPC_URL")
        val txid = System.getenv("PARANO1D_TXID")
        val address = System.getenv("PARANO1D_ADDRESS")
        val receiptFile = System.getenv("PARANO1D_RECEIPT_FILE")
        assumeTrue(!url.isNullOrBlank() && !txid.isNullOrBlank() && !address.isNullOrBlank() && !receiptFile.isNullOrBlank())
        val proof = File(receiptFile).readText().trim()
        val client = HttpClient(CIO)
        try {
            val rpc = Parano1dCoreRpc(url, client)
            val validated = rpc.validateAddress(address)!!
            val receipt = rpc.verifyReceipt(proof)
            assertTrue(receipt.merkleValid && receipt.canonical && receipt.confirmed)
            val summary = receipt.summary!!
            assertEquals(txid, summary.transactionId)
            val output = summary.outputs.single { it.owner == validated.canonical }
            val amount = output.amountMicroNoid.toLong()
            val commitment = ChainRecipient.commitment("parano1d", 8, 1, ByteArray(32) { 1 }, 0, validated.owner, amount)
            val terms = conformanceTerms(8, commitment, amount = amount)
            val store = InMemoryEvidenceWatchStore()
            val connector = Parano1dEvidenceConnector(8, "testnet", conformanceIndexer(terms), store, AcceptingSigner(), 18, rpc)
            assertTrue(connector.register(watchRequest(terms, address)) is RegisterResult.Registered)
            val request = evidenceRequest(terms, EventLocator(txid)).copy(proof = proof)

            val wrongTxid = connector.attest(request.copy(locator = EventLocator("cd".repeat(32))))
            assertEquals("wrong_txid", (wrongTxid as AttestOutcome.Rejected).reason)

            val mutated = proof.hexToBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }.toHex()
            val tampered = connector.attest(request.copy(proof = mutated)) as AttestOutcome.Rejected
            assertTrue(tampered.reason in setOf("invalid_receipt", "invalid_merkle", "noncanonical_receipt"))

            val prematureRpc = object : Parano1dEvidenceRpc by rpc {
                override suspend fun headHeight(): Long = summary.claimedHeight + 16
            }
            val premature = Parano1dEvidenceConnector(8, "testnet", conformanceIndexer(terms), store, AcceptingSigner(), 18, prematureRpc)
            assertEquals(AttestOutcome.Pending(17, 18), premature.attest(request))

            val accepted = connector.attest(request) as AttestOutcome.Accepted
            val expected = ChainEvent.eventId(ChainEvent.eventBytes(
                "parano1d", 8, "testnet", commitment, ByteArray(32), terms.dealId,
                amount.toULong(), EventLocator(txid), summary.claimedHeight.toULong(),
            ))
            assertEquals(expected.toHex(), accepted.stamp.eventDigest)
            assertTrue(connector.isCurrent(accepted.stamp))
            val watch = store.find("parano1d", terms.dealId.toHex(), 0)
            assertEquals(EvidenceWatchStatus.SIGNED, watch?.status)
            assertEquals(proof, watch?.proof)
        } finally {
            client.close()
        }
    }
}
