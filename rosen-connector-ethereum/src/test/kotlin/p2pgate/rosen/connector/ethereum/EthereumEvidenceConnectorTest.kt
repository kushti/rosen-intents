package p2pgate.rosen.connector.ethereum

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.*
import p2pgate.rosen.evidence.testing.*
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class EthereumEvidenceConnectorTest {
    private val address = "11".repeat(20)
    private val token = "22".repeat(20)

    @Test
    fun `native ETH transfer signs and health checks network`() = runTest {
        val commitment = ChainRecipient.commitment("ethereum", 6, 1, ByteArray(32) { 1 }, 0, address.hexToBytes(), 100_000)
        val terms = conformanceTerms(6, commitment)
        val rpc = FakeEthereumRpc(address, token)
        val connector = EthereumEvidenceConnector(6, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc)
        connector.register(watchRequest(terms, address))
        rpc.head = 101
        val accepted = connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 0)))
        assertTrue(accepted is AttestOutcome.Accepted)
        assertTrue(connector.health().components.getValue("ethereum"))
        rpc.chainId = 7uL
        assertTrue(!connector.health().components.getValue("ethereum"))
        rpc.blocks[100] = ChainBlockRef(100, "reorged")
        connector.checkReorgs()
        assertTrue(!connector.isCurrent(accepted.stamp))
    }

    @Test
    fun `ERC20 log requires exact token and amount`() = runTest {
        val asset = ByteArray(32) { 9 }
        val commitment = ChainRecipient.commitment("ethereum", 6, 1, ByteArray(32) { 1 }, 0, address.hexToBytes(), 100_000)
        val terms = conformanceTerms(6, commitment, asset)
        val rpc = FakeEthereumRpc(address, token)
        val connector = EthereumEvidenceConnector(
            6, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc,
            tokenContracts = mapOf(asset.toHex() to token),
        )
        connector.register(watchRequest(terms, address))
        rpc.head = 101
        assertTrue(connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 1))) is AttestOutcome.Accepted)
    }

    @Test
    fun `mainnet USDT registration binds the concrete token and service commitment`() = runTest {
        val usdtContract = "dac17f958d2ee523a2206206994597c13d831ec7"
        val usdtAsset = "000000000000000000000000$usdtContract"
        val amount = 100_000_000L
        val commitment = ChainRecipient.commitment("ethereum", 6, 1, ByteArray(32) { 1 }, 0, address.hexToBytes(), amount)
        val terms = conformanceTerms(6, commitment, usdtAsset.hexToBytes(), amount)
        val connector = EthereumEvidenceConnector(
            6, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 12,
            FakeEthereumRpc(address, token), tokenContracts = mapOf(usdtAsset to usdtContract),
        )

        assertTrue(connector.register(watchRequest(terms, address)) is RegisterResult.Registered)
    }

    @Test
    fun `failed ERC20 receipt is rejected without signing`() = runTest {
        val asset = ByteArray(32) { 9 }
        val commitment = ChainRecipient.commitment("ethereum", 6, 1, ByteArray(32) { 1 }, 0, address.hexToBytes(), 100_000)
        val terms = conformanceTerms(6, commitment, asset)
        val rpc = FakeEthereumRpc(address, token).apply { tx = tx.copy(success = false) }
        val connector = EthereumEvidenceConnector(
            6, "mainnet", conformanceIndexer(terms), InMemoryEvidenceWatchStore(), AcceptingSigner(), 1, rpc,
            tokenContracts = mapOf(asset.toHex() to token),
        )
        connector.register(watchRequest(terms, address))
        assertEquals("failed_receipt", (connector.attest(evidenceRequest(terms, EventLocator("ab".repeat(32), 1))) as AttestOutcome.Rejected).reason)
    }
}

private class FakeEthereumRpc(address: String, token: String) : EthereumEvidenceRpc {
    var head = 100L
    var chainId = 6uL
    var tx = EthereumTransaction(
        success = true, nativeRecipient = address, nativeAmount = 100_000uL,
        logs = listOf(EthereumLog(token, address, 100_000uL, 1)), blockHeight = 100, blockHash = "block-100",
    )
    val blocks = mutableMapOf(100L to ChainBlockRef(100, "block-100"))

    override suspend fun transaction(txid: String): EthereumTransaction = tx
    override suspend fun blockAt(height: Long): ChainBlockRef? = blocks[height]
    override suspend fun headHeight(): Long = head
    override suspend fun networkChainId(): ULong = chainId
}
