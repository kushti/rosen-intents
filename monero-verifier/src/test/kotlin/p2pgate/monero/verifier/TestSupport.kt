package p2pgate.monero.verifier

object TestSupport {
    const val MAINNET_1 = "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"
    const val MAINNET_2 = "44Kbx4sJ7JDRDV5aAhLJzQCjDz2ViLRduE3ijDZu3osWKBjMGkV1XPk4pfDUMqt1Aiezvephdqm6YD19GKFD9ZcXVUTp6BW"
    const val MAINNET_INTEGRATED = "4BxSHvcgTwf25WooY4BVmgdcKwZu5EksVZSZkDd6ooxSVVqQ4ubxXkhLF6hEqtw96i9cf3cVfLw8UWe95bdDKfRQeYtPwLm1Jiw7AKt2LY"
    const val TESTNET_1 = "9ujeXrjzf7bfeK3KZdCqnYaMwZVFuXemPU8Ubw335rj2FN1CdMiWNyFV3ksEfMFvRp9L9qum5UxkP5rN9aLcPxbH1au4WAB"
}

/** Says every output of a transaction pays the address; the proof was made by the payer unless it starts with `InProofV2`. */
val AllOutputsPaid = p2pgate.monero.verifier.PaidOutputFinder { tx, _, _, proof ->
    p2pgate.monero.verifier.PaidOutputs(byPayer = !proof.startsWith("InProofV2"), keys = tx.outputKeys)
}

class FakeDaemonRpc(
    var height: Long = 2_000,
    var targetHeight: Long = 2_000,
) : MoneroDaemonRpc {
    val txs = mutableMapOf<String, DaemonTx>()
    val headers = mutableMapOf<Long, DaemonBlockHeader>()

    /** Blocks set by a test; a height without one is built from [headers] and the mined [txs] at that height. */
    val blocks = mutableMapOf<Long, DaemonBlock>()

    override suspend fun getTransactions(txids: List<String>): List<DaemonTx> = txids.mapNotNull { txs[it] }
    override suspend fun getInfo(): DaemonInfo = DaemonInfo(height, targetHeight)
    override suspend fun getBlockHeaderByHeight(height: Long): DaemonBlockHeader =
        headers[height] ?: throw MoneroRpcException("no block header at height $height")

    override suspend fun getBlockByHeight(height: Long): DaemonBlock = blocks[height] ?: DaemonBlock(
        height,
        getBlockHeaderByHeight(height).hash,
        txs.values.filter { it.blockHeight == height && !it.inPool }.map { it.txHash.lowercase() },
    )
}

class FakeWalletRpc(
    var result: TxProofResult = TxProofResult(good = true, inPool = false, received = 1_000_000_000_000uL),
) : MoneroWalletRpc {
    var alive = true

    /** Per-txid verdicts; a txid without one gets [result]. */
    val results = mutableMapOf<String, TxProofResult>()

    override suspend fun checkTxProof(txid: String, address: String, message: String, proof: String): TxProofResult = results[txid] ?: result
    override suspend fun getHeight(): Long =
        if (alive) 2_000L else throw MoneroRpcException("wallet rpc down")
}

class RecordingEventLog : EventLog {
    val lines = mutableListOf<String>()
    override fun info(message: String) {
        lines += message
    }

    override fun warn(message: String) {
        lines += message
    }
}
