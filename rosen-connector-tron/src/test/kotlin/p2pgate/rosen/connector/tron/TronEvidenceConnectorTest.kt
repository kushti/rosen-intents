package p2pgate.rosen.connector.tron

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.toHex

class TronEvidenceConnectorTest {
    private val address = "TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t"

    @Test
    fun `native TRX transfer signs and reorg invalidates evidence`() = runTest {
        val commitment = ChainRecipient.commitment("tron", 5, 1, ByteArray(32) { 1 }, 0, TronAddress.decode(address), 100_000)
        val terms = conformanceTerms(5, commitment)
        val rpc = FakeTronRpc(address)
        val connector = TronEvidenceConnector(5, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        assertTrue(connector.register(watchRequest(terms, address)) is RegisterResult.Registered)
        assertEquals("wrong_log_index", (connector.attest(evidenceRequest(terms, EventLocator("ef".repeat(32), 1))) as AttestOutcome.Rejected).reason)
        rpc.head = 101
        val accepted = connector.attest(evidenceRequest(terms, EventLocator("ef".repeat(32), 0)))
        assertTrue(accepted is AttestOutcome.Accepted)
        rpc.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `TRC20 log requires contract recipient amount and index`() = runTest {
        val asset = ByteArray(32) { 9 }
        val commitment = ChainRecipient.commitment("tron", 5, 1, ByteArray(32) { 1 }, 0, TronAddress.decode(address), 100_000)
        val terms = conformanceTerms(5, commitment, asset)
        val rpc = FakeTronRpc(address)
        val connector = TronEvidenceConnector(
            5, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc,
            tokenContracts = mapOf(asset.toHex() to address),
        )
        connector.register(watchRequest(terms, address))
        rpc.head = 101
        rpc.tx = rpc.tx.copy(logs = rpc.tx.logs.map { it.copy(amount = 99_999uL) })
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(terms, EventLocator("ef".repeat(32), 1))) as AttestOutcome.Rejected).reason)
        rpc.tx = rpc.tx.copy(logs = rpc.tx.logs.map { it.copy(amount = 100_000uL) })
        assertTrue(connector.attest(evidenceRequest(terms, EventLocator("ef".repeat(32), 1))) is AttestOutcome.Accepted)
    }

    @Test
    fun `failed receipt is rejected`() = runTest {
        val commitment = ChainRecipient.commitment("tron", 5, 1, ByteArray(32) { 1 }, 0, TronAddress.decode(address), 100_000)
        val terms = conformanceTerms(5, commitment)
        val rpc = FakeTronRpc(address).apply { tx = tx.copy(success = false) }
        val connector = TronEvidenceConnector(5, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        connector.register(watchRequest(terms, address))
        assertEquals("failed_receipt", (connector.attest(evidenceRequest(terms, EventLocator("ef".repeat(32), 0))) as AttestOutcome.Rejected).reason)
    }
}

private class FakeTronRpc(address: String) : TronEvidenceRpc {
    var head = 100L
    private val recipient = TronAddress.decode(address).toHex()
    private val contract = recipient
    var tx = TronTransaction(
        success = true, nativeRecipient = recipient, nativeAmount = 100_000uL,
        logs = listOf(TronLog(contract, recipient.takeLast(40), 100_000uL, 1)), blockHeight = 100, blockHash = "block-100",
    )
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))

    override suspend fun transaction(txid: String): TronTransaction = tx
    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = head
}
