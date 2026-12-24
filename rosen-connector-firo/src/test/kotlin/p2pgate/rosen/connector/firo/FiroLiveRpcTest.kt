package p2pgate.rosen.connector.firo

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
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
import p2pgate.rosen.evidence.JsonRpcAuthorization
import p2pgate.rosen.evidence.RegisterResult
import p2pgate.rosen.evidence.testing.AcceptingSigner
import p2pgate.rosen.evidence.testing.conformanceIndexer
import p2pgate.rosen.evidence.testing.conformanceTerms
import p2pgate.rosen.evidence.testing.evidenceRequest
import p2pgate.rosen.evidence.testing.watchRequest
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class FiroLiveRpcTest {
    @Test
    fun `real testnet output passes connector and negative evidence checks`() = runTest {
        assumeTrue(System.getProperty("rosen.liveFiro") == "true" || System.getenv("ROSEN_LIVE_FIRO") == "true")
        val url = System.getenv("FIRO_RPC_URL")
        val txid = System.getenv("FIRO_TXID")
        val address = System.getenv("FIRO_ADDRESS")
        val vout = System.getenv("FIRO_VOUT")?.toLongOrNull()
        assumeTrue(!url.isNullOrBlank() && !txid.isNullOrBlank() && !address.isNullOrBlank() && vout != null)
        val outputIndex = requireNotNull(vout)
        val client = HttpClient(CIO)
        try {
            val authorization = JsonRpcAuthorization.basic(
                System.getenv("FIRO_RPC_USERNAME"), System.getenv("FIRO_RPC_PASSWORD"),
            )
            val rpc = FiroCoreRpc(url, client, authorization)
            val script = rpc.validateAddress(address)!!
            val transaction = rpc.transaction(txid)!!
            val output = transaction.outputs.single { it.index == outputIndex }
            assertEquals(script, output.scriptPubKey)
            val amount = output.amountSatoshis.toLong()
            val inclusionHeight = transaction.blockHeight!!
            val locator = EventLocator(txid, outputIndex)
            val commitment = ChainRecipient.commitment("firo", 7, 1, ByteArray(32) { 1 }, 0, script.hexToBytes(), amount)
            val terms = conformanceTerms(7, commitment, amount = amount)
            val store = InMemoryEvidenceWatchStore()
            val connector = FiroEvidenceConnector(7, "testnet", conformanceIndexer(terms), store, AcceptingSigner(), 2, rpc)
            assertTrue(connector.register(watchRequest(terms, address).copy(minConfirmations = 2)) is RegisterResult.Registered)
            val request = evidenceRequest(terms, locator)

            val mismatchedRpc = object : FiroEvidenceRpc by rpc {
                override suspend fun transaction(txid: String): FiroTransaction = transaction.copy(transactionId = "cd".repeat(32))
            }
            val mismatched = FiroEvidenceConnector(7, "testnet", conformanceIndexer(terms), store, AcceptingSigner(), 2, mismatchedRpc)
            assertEquals("wrong_txid", (mismatched.attest(request) as AttestOutcome.Rejected).reason)
            assertEquals("wrong_vout", (connector.attest(request.copy(locator = EventLocator(txid, outputIndex + 100))) as AttestOutcome.Rejected).reason)

            val prematureRpc = object : FiroEvidenceRpc by rpc {
                override suspend fun transaction(txid: String): FiroTransaction = transaction.copy(chainLock = false)
                override suspend fun headHeight(): Long = inclusionHeight
                override suspend fun chainLocked(height: Long, hash: String): Boolean = false
            }
            val premature = FiroEvidenceConnector(7, "testnet", conformanceIndexer(terms), store, AcceptingSigner(), 2, prematureRpc)
            assertEquals(AttestOutcome.Pending(0, 2), premature.attest(request))

            val accepted = connector.attest(request) as AttestOutcome.Accepted
            val expected = ChainEvent.eventId(ChainEvent.eventBytes(
                "firo", 7, "testnet", commitment, ByteArray(32), terms.dealId,
                amount.toULong(), locator, inclusionHeight.toULong(),
            ))
            assertEquals(expected.toHex(), accepted.stamp.eventDigest)
            assertTrue(connector.isCurrent(accepted.stamp))
            val watch = store.find("firo", terms.dealId.toHex(), 0)
            assertEquals(EvidenceWatchStatus.SIGNED, watch?.status)
            assertEquals(inclusionHeight, watch?.inclusionHeight)
            assertEquals(transaction.blockHash, watch?.inclusionBlockHash)
        } finally {
            client.close()
        }
    }
}
