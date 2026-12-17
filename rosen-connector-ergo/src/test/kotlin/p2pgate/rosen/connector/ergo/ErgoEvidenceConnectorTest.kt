package p2pgate.rosen.connector.ergo

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.RosenToken
import p2pgate.rosen.offchain.toHex
import sigmastate.crypto.DLogProtocol

class ErgoEvidenceConnectorTest {
    @Test
    fun `valid native output signs and wrong output is rejected`() = runTest {
        val address = testAddress()
        val proposition = Address.create(address).ergoAddress.script().bytes()
        val commitment = ChainRecipient.commitment("ergo", 4, 1, ByteArray(32) { 1 }, 0, proposition, 100_000)
        val terms = conformanceTerms(4, commitment)
        val rpc = FakeErgoRpc(address, proposition.toHex())
        val connector = ErgoEvidenceConnector(4, "testnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        connector.register(watchRequest(terms, address))
        assertEquals("wrong_output", (connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 2))) as AttestOutcome.Rejected).reason)
        rpc.head = 101
        val accepted = connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 1)))
        assertTrue(accepted is AttestOutcome.Accepted)
        rpc.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `token output requires exact token and amount`() = runTest {
        val address = testAddress()
        val proposition = Address.create(address).ergoAddress.script().bytes()
        val token = ByteArray(32) { 9 }
        val commitment = ChainRecipient.commitment("ergo", 4, 1, ByteArray(32) { 1 }, 0, proposition, 100_000)
        val terms = conformanceTerms(4, commitment, token)
        val rpc = FakeErgoRpc(address, proposition.toHex())
        val connector = ErgoEvidenceConnector(4, "testnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc, token)
        connector.register(watchRequest(terms, address))
        rpc.head = 101
        rpc.tx = rpc.tx.copy(outputs = rpc.tx.outputs.map {
            if (it.index == 1L) it.copy(tokens = listOf(RosenToken(token.toHex(), 100_000))) else it
        })
        assertTrue(connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 1))) is AttestOutcome.Accepted)
    }

    @Test
    fun `token evidence rejects wrong asset amount and recipient`() = runTest {
        val address = testAddress()
        val proposition = Address.create(address).ergoAddress.script().bytes()
        val token = ByteArray(32) { 9 }
        val commitment = ChainRecipient.commitment("ergo", 4, 1, ByteArray(32) { 1 }, 0, proposition, 100_000)
        val terms = conformanceTerms(4, commitment, token)
        val rpc = FakeErgoRpc(address, proposition.toHex())
        val connector = ErgoEvidenceConnector(4, "testnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc, token)
        connector.register(watchRequest(terms, address))
        rpc.head = 101

        rpc.tx = rpc.tx.copy(outputs = rpc.tx.outputs.map {
            if (it.index == 1L) it.copy(tokens = listOf(RosenToken("08".repeat(32), 100_000))) else it
        })
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 1))) as AttestOutcome.Rejected).reason)

        rpc.tx = rpc.tx.copy(outputs = rpc.tx.outputs.map {
            if (it.index == 1L) it.copy(tokens = listOf(RosenToken(token.toHex(), 99_999))) else it
        })
        assertEquals("wrong_amount", (connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 1))) as AttestOutcome.Rejected).reason)

        rpc.tx = rpc.tx.copy(outputs = rpc.tx.outputs.map {
            if (it.index == 1L) it.copy(propositionBytes = "00", tokens = listOf(RosenToken(token.toHex(), 100_000))) else it
        })
        assertEquals("wrong_recipient", (connector.attest(evidenceRequest(terms, EventLocator("cd".repeat(32), 1))) as AttestOutcome.Rejected).reason)
    }
}

private fun testAddress(): String = Address.fromSigmaBoolean(
    DLogProtocol.DLogProverInput(java.math.BigInteger.TEN).publicImage(), NetworkType.TESTNET,
).toString()

private class FakeErgoRpc(address: String, proposition: String) : ErgoEvidenceRpc {
    var head = 100L
    var tx = ErgoEvidenceTransaction(
        listOf(ErgoOutput(0, "00", 100_000uL, emptyList()), ErgoOutput(1, proposition, 100_000uL, emptyList())), 100, "block-100",
    )
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))

    override suspend fun transaction(txid: String): ErgoEvidenceTransaction = tx
    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = head
}
