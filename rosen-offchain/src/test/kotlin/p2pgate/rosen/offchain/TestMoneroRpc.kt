package p2pgate.rosen.offchain

import p2pgate.monero.verifier.DaemonBlock
import p2pgate.monero.verifier.DaemonBlockHeader
import p2pgate.monero.verifier.DaemonInfo
import p2pgate.monero.verifier.DaemonTx
import p2pgate.monero.verifier.EventLog
import p2pgate.monero.verifier.MoneroDaemonRpc
import p2pgate.monero.verifier.MoneroWalletRpc
import p2pgate.monero.verifier.TxProofResult

/** Says every output of a transaction pays the address; the proof was made by the payer unless it starts with `InProofV2`. */
val AllOutputsPaid = p2pgate.monero.verifier.PaidOutputFinder { tx, _, _, proof ->
    p2pgate.monero.verifier.PaidOutputs(byPayer = !proof.startsWith("InProofV2"), keys = tx.outputKeys)
}

class FakeDaemonRpc(var height: Long = 2000) : MoneroDaemonRpc {
    val txs = mutableMapOf<String, DaemonTx>()
    val headers = mutableMapOf<Long, DaemonBlockHeader>()
    override suspend fun getTransactions(txids: List<String>): List<DaemonTx> = txids.mapNotNull { txs[it] }
    override suspend fun getInfo(): DaemonInfo = DaemonInfo(height, height)
    override suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader = headers[height] ?: error("missing block header")
    override suspend fun getBlockByHeight(height: Long): DaemonBlock = DaemonBlock(
        height,
        getBlockHeaderByHeight(height).hash,
        txs.values.filter { it.blockHeight == height && !it.inPool }.map { it.txHash.lowercase() },
    )
}

class FakeWalletRpc : MoneroWalletRpc {
    var result = TxProofResult(good = true, inPool = false, received = 1_000_000_000_000uL)
    override suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult = result
    override suspend fun getHeight(): Long = 2000
}

class RecordingEventLog : EventLog {
    val lines = mutableListOf<String>()
    override fun info(message: String) { lines += message }
    override fun warn(message: String) { lines += message }
}
