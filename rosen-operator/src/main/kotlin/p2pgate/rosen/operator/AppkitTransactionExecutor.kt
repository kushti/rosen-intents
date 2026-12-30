package p2pgate.rosen.operator

import java.math.BigInteger
import org.ergoplatform.ErgoAddress
import org.ergoplatform.appkit.ColdErgoClient
import org.ergoplatform.appkit.NetworkType
import p2pgate.rosen.offchain.*

interface TransactionExecutor {
    suspend fun execute(action: ActionRecord): ActionRecord
    suspend fun retry(actionId: String): ActionRecord
}

class AppkitTransactionExecutor(
    private val outbox: ActionOutbox,
    private val store: OperatorStore,
    private val builder: RosenAppkitTransactionBuilder,
    private val client: ColdErgoClient,
    private val node: RosenErgoNode,
    private val secret: BigInteger,
    private val additionalTrees: (ActionRecord) -> Map<String, sigma.ast.ErgoTree> = { emptyMap() },
) : TransactionExecutor {
    override suspend fun execute(action: ActionRecord): ActionRecord = try {
        val unsigned = builder.withAdditionalTrees(additionalTrees(action)).build(action.transaction, contextTypes(action.type))
        val signed = client.execute { context ->
            context.newProverBuilder().withDLogSecret(secret).build().sign(unsigned)
        }
        // With pretty printing AppKit writes the scripts as text instead of hex.
        val signedJson = signed.toJson(false)
        outbox.markSigned(action.id, signed.toBytes().toHex(), signedJson, signed.id)
        val nodeId = node.submitTransaction(signedJson)
        require(nodeId == signed.id) { "node returned a different transaction id" }
        outbox.markBroadcast(action.id, signed.id)
    } catch (error: Throwable) {
        outbox.markFailed(action.id, error.message ?: error::class.simpleName.orEmpty())
        throw error
    }

    override suspend fun retry(actionId: String): ActionRecord = try {
        val signedJson = outbox.signedJsonForRetry(actionId)
        val record = store.findAction(actionId) ?: error("unknown action")
        val nodeId = node.submitTransaction(signedJson)
        require(nodeId == record.broadcastId) { "node returned a different transaction id" }
        outbox.markBroadcast(actionId, record.broadcastId!!)
    } catch (error: Throwable) {
        outbox.markFailed(actionId, error.message ?: error::class.simpleName.orEmpty())
        throw error
    }

    companion object {
        fun create(
            outbox: ActionOutbox,
            store: OperatorStore,
            adapter: RosenAppkitAdapter,
            network: String,
            changeAddress: ErgoAddress,
            node: RosenErgoNode,
            secret: BigInteger,
            additionalTrees: (ActionRecord) -> Map<String, sigma.ast.ErgoTree> = { emptyMap() },
        ): AppkitTransactionExecutor {
            val networkType = if (network.equals("mainnet", true)) NetworkType.MAINNET else NetworkType.TESTNET
            val minerFeeTree = mapOf(RosenLiveTransactionSupport.minerFeeScriptHash to RosenLiveTransactionSupport.minerFeeTree)
            val executor = AppkitTransactionExecutor(
                outbox,
                store,
                RosenAppkitTransactionBuilder(adapter.withAdditionalTrees(minerFeeTree), networkType, changeAddress),
                ColdErgoClient(networkType, rosenColdParameters(networkType)),
                node,
                secret,
                additionalTrees,
            )
            return executor
        }
    }
}

internal fun contextTypes(type: OperatorActionType): Map<Int, RosenContextTypes> = when (type) {
    OperatorActionType.OPEN_DISPUTE -> mapOf(
        0 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
        2 to RosenContextTypes(byteVariables = setOf(0, 1, 2, 4, 6, 12)),
        3 to RosenContextTypes(byteVariables = setOf(0)),
    )
    OperatorActionType.VOTE -> mapOf(
        0 to RosenContextTypes(byteVariables = setOf(0, 1)),
        1 to RosenContextTypes(byteVariables = setOf(0)),
    )
    OperatorActionType.FINALIZE_DISPUTE -> mapOf(0 to RosenContextTypes(byteVariables = setOf(0)))
    OperatorActionType.DISSOLVE_POOL -> mapOf(0 to RosenContextTypes(byteVariables = setOf(0)))
}
