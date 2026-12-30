package p2pgate.rosen.connector.monero

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.monero.Network
import p2pgate.monero.verifier.*
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.toHex

class MoneroEvidenceConnectorTest {
    @Test
    fun `connector delegates registration rejection health and reorg checks`() = runTest {
        val terms = conformanceTerms(1, ByteArray(32) { 1 })
        val connector = MoneroEvidenceConnector(
            1, conformanceIndexer(terms), InMemoryEvidenceWatchStore(), FakeDaemon, FakeWallet,
            AcceptingSigner(), Network.MAINNET, 10, TestLog,
        )
        assertEquals("address", (connector.register(watchRequest(terms, "bad")) as RegisterResult.Invalid).field)
        assertEquals("unknown_deal", (connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32)))) as AttestOutcome.Rejected).reason)
        assertEquals(mapOf("moneroDaemon" to true, "moneroWallet" to true), connector.health().components)
        assertTrue(!connector.isCurrent(PaymentStamp("", "", terms.dealId.toHex(), 0, "ab".repeat(32), "1000", 0, "")))
        connector.checkReorgs()
    }
}

private object FakeDaemon : MoneroDaemonRpc {
    override suspend fun getTransactions(txids: List<String>): List<DaemonTx> = emptyList()
    override suspend fun getInfo(): DaemonInfo = DaemonInfo(100, 100)
    override suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader = DaemonBlockHeader(height, "block")
    override suspend fun getBlockByHeight(height: Long): DaemonBlock = DaemonBlock(height, "block", emptyList())
}

private object FakeWallet : MoneroWalletRpc {
    override suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult =
        TxProofResult(good = true, inPool = false, received = 100_000uL)
    override suspend fun getHeight(): Long = 100
}

private object TestLog : EventLog {
    override fun info(message: String) = Unit
    override fun warn(message: String) = Unit
}
