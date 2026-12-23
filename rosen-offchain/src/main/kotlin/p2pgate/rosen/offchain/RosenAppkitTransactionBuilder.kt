package p2pgate.rosen.offchain

import org.ergoplatform.ErgoAddress
import org.ergoplatform.appkit.BlockHeader
import org.ergoplatform.appkit.BlockchainDataSource
import org.ergoplatform.appkit.BlockchainParameters
import org.ergoplatform.appkit.InputBox
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.appkit.SignedTransaction
import org.ergoplatform.appkit.Transaction
import org.ergoplatform.appkit.impl.BlockchainContextImpl
import org.ergoplatform.appkit.impl.NodeInfoParameters
import org.ergoplatform.appkit.impl.UnsignedTransactionImpl
import org.ergoplatform.restapi.client.NodeInfo
import org.ergoplatform.restapi.client.Parameters
import org.ergoplatform.sdk.ErgoToken
import org.ergoplatform.sdk.wallet.protocol.context.BlockchainStateContext
import p2pgate.contracts.SigmaBridge
import sigma.Coll
import sigma.Header
import sigma.PreHeader
import sigmastate.crypto.DLogProtocol

/** Builds unsigned AppKit transactions with offline blockchain context and explicit token burns. */
class RosenAppkitTransactionBuilder(
    private val adapter: RosenAppkitAdapter,
    private val networkType: NetworkType,
    private val changeAddress: ErgoAddress,
) {
    fun build(
        transaction: ChainTransaction,
        types: Map<Int, RosenContextTypes>,
        timestampMs: Long = System.currentTimeMillis(),
    ): UnsignedTransactionImpl = UnsignedTransactionImpl(
        adapter.unsignedTransaction(transaction, types),
        adapter.extendedInputs(transaction, types),
        adapter.boxes(transaction.dataInputs),
        changeAddress,
        OfflineStateContext(preHeader(transaction.height, timestampMs)),
        BlockchainContextImpl(OfflineDataSource(networkType), networkType),
        burnedTokens(transaction),
    )

    fun withAdditionalTrees(additionalTrees: Map<String, sigma.ast.ErgoTree>): RosenAppkitTransactionBuilder =
        if (additionalTrees.isEmpty()) this else RosenAppkitTransactionBuilder(adapter.withAdditionalTrees(additionalTrees), networkType, changeAddress)

    private fun burnedTokens(transaction: ChainTransaction): List<ErgoToken> {
        val inputs = transaction.inputs.flatMap { it.tokens }.groupBy { it.id }.mapValues { (_, tokens) -> tokens.sumOf { it.amount } }
        val outputs = transaction.outputs.flatMap { it.tokens }.groupBy { it.id }.mapValues { (_, tokens) -> tokens.sumOf { it.amount } }
        return inputs.mapNotNull { (id, amount) ->
            val burned = amount - outputs.getOrDefault(id, 0L)
            if (burned > 0) ErgoToken(id, burned) else null
        }.sortedBy { it.id.toString() }
    }

    private fun preHeader(height: Int, timestampMs: Long): PreHeader {
        val generator = DLogProtocol.DLogProverInput(java.math.BigInteger.ONE).publicImage().value()
        return sigmastate.eval.CPreHeader.apply(
            4, SigmaBridge.collFrom(ByteArray(32)), timestampMs, 0L, height,
            sigma.data.CGroupElement.apply(generator), SigmaBridge.collFrom(byteArrayOf(1, 1, 1)),
        )
    }
}

private class OfflineStateContext(private val preHeader: PreHeader) : BlockchainStateContext() {
    override fun sigmaPreHeader(): PreHeader = preHeader
    override fun sigmaLastHeaders(): Coll<Header> = sigma.`package`.Colls().fromItems(
        SigmaBridge.indexedSeq<Header>(emptyList()), sigma.`package`.HeaderRType(),
    )
    override fun previousStateDigest(): Coll<Any> = SigmaBridge.collFrom(ByteArray(32))
}

private class OfflineDataSource(private val networkType: NetworkType) : BlockchainDataSource {
    override fun getParameters(): BlockchainParameters = rosenColdParameters(networkType)
    override fun getLastBlockHeaders(n: Int, wait: Boolean): List<BlockHeader> = emptyList()
    override fun getBoxById(id: String, includeMempool: Boolean, includeMempoolSpent: Boolean): InputBox =
        throw UnsupportedOperationException("offline build")
    override fun sendTransaction(tx: SignedTransaction): String = throw UnsupportedOperationException("offline build")
    override fun getUnspentBoxesFor(address: org.ergoplatform.appkit.Address, offset: Int, limit: Int): List<InputBox> = emptyList()
    override fun getUnconfirmedUnspentBoxesFor(address: org.ergoplatform.appkit.Address, offset: Int, limit: Int): List<InputBox> = emptyList()
    override fun getUnconfirmedTransactions(offset: Int, limit: Int): List<Transaction> = emptyList()
}

fun rosenColdParameters(networkType: NetworkType): BlockchainParameters {
    val nodeInfo = NodeInfo()
    nodeInfo.network = networkType.verboseName
    val params = Parameters()
    params.storageFeeFactor(1_250_000)
    params.minValuePerByte(360)
    params.maxBlockSize(1_048_576)
    params.maxBlockCost(10_000_000)
    params.blockVersion(4)
    params.tokenAccessCost(100)
    params.inputCost(2_000)
    params.dataInputCost(100)
    params.outputCost(100)
    nodeInfo.parameters(params)
    return NodeInfoParameters(nodeInfo)
}
