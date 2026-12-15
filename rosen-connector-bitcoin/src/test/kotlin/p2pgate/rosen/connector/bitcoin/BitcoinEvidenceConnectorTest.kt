package p2pgate.rosen.connector.bitcoin

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.toHex

class BitcoinEvidenceConnectorTest {
    @Test
    fun `valid output signs exact digest and reorg invalidates it`() = runTest {
        val script = "51"
        val address = "bitcoin-address"
        val commitment = ChainRecipient.commitment("bitcoin", 3, 1, ByteArray(32) { 1 }, 0, byteArrayOf(0x51), 100_000)
        val terms = conformanceTerms(3, commitment)
        val rpc = FakeBitcoinRpc(address to script)
        val connector = BitcoinEvidenceConnector(3, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        assertTrue(connector.register(watchRequest(terms, address)) is RegisterResult.Registered)
        rpc.head = 101
        val accepted = connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 1)))
        val stamp = (accepted as AttestOutcome.Accepted).stamp
        val expected = ChainEvent.eventId(ChainEvent.eventBytes(
            "bitcoin", 3, "mainnet", commitment, ByteArray(32), terms.dealId, 100_000uL, EventLocator("ab".repeat(32), 1), 100uL,
        ))
        assertEquals(expected.toHex(), stamp.eventDigest)
        assertEquals("already_signed", (connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 1))) as AttestOutcome.Rejected).reason)
        rpc.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(stamp))
    }

    @Test
    fun `wrong output amount and pending confirmation are rejected without signing`() = runTest {
        val address = "bitcoin-address"
        val commitment = ChainRecipient.commitment("bitcoin", 3, 1, ByteArray(32) { 1 }, 0, byteArrayOf(0x51), 100_000)
        val terms = conformanceTerms(3, commitment)
        val rpc = FakeBitcoinRpc(address to "51")
        rpc.tx = rpc.tx.copy(outputs = rpc.tx.outputs.map { if (it.index == 1L) it.copy(amountSatoshis = 99_999uL) else it })
        val connector = BitcoinEvidenceConnector(3, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        connector.register(watchRequest(terms, address))
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 1))) as AttestOutcome.Rejected).reason)
        rpc.tx = rpc.tx.copy(outputs = listOf(BitcoinOutput(0, "00", 100_000uL), BitcoinOutput(1, "51", 100_000uL)))
        assertEquals("wrong_vout", (connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 2))) as AttestOutcome.Rejected).reason)
    }
}

private class FakeBitcoinRpc(addressScript: Pair<String, String>) : BitcoinEvidenceRpc {
    private val address = addressScript.first
    private val script = addressScript.second
    var head = 100L
    var tx = BitcoinTransaction(
        listOf(BitcoinOutput(0, "00", 100_000uL), BitcoinOutput(1, "51", 100_000uL)), 100, "block-100",
    )
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))

    override suspend fun validateAddress(address: String): String? = if (address == this.address) script else null
    override suspend fun transaction(txid: String): BitcoinTransaction = tx
    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = head
}
