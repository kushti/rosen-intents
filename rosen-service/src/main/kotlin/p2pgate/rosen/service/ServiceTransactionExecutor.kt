package p2pgate.rosen.service

import java.math.BigInteger
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.ergoplatform.appkit.ColdErgoClient
import org.ergoplatform.appkit.impl.ErgoTreeContract
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.contracts.TestPreHeader
import p2pgate.rosen.offchain.RosenAppkitTransactionBuilder
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenRuntimeContracts
import p2pgate.rosen.offchain.rosenColdParameters
import p2pgate.rosen.offchain.toHex
import sigma.ast.ErgoTree
import sigma.interpreter.ProverResult

interface ServiceTransactionExecutor {
    suspend fun execute(action: ServiceActionRecord): ServiceActionRecord
    suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord
}

class AppkitServiceTransactionExecutor(
    private val store: ServiceStore,
    private val contracts: RosenRuntimeContracts,
    network: String,
    private val fundingTree: ErgoTree,
    private val node: RosenErgoNode,
    private val secret: BigInteger,
    private val indexer: p2pgate.rosen.offchain.RosenIndexer,
) : ServiceTransactionExecutor {
    private val networkType = if (network.equals("mainnet", true)) NetworkType.MAINNET else NetworkType.TESTNET
    private val additionalTrees = mapOf(
        SigmaBridge.blake2b256(fundingTree.bytes()).toHex() to fundingTree,
        ServiceTransactionSupport.minerFeeScriptHash to ServiceTransactionSupport.minerFeeTree,
    )
    private val changeAddress = ErgoTreeContract(fundingTree, networkType).toAddress().ergoAddress

    private fun actionTrees(action: ServiceActionRecord): Map<String, ErgoTree> {
        val backup = store.deal(action.dealId)?.backupRecipientTree?.takeIf { it.isNotBlank() } ?: return additionalTrees
        val tree = ErgoTree.fromHex(backup)
        return additionalTrees + (SigmaBridge.blake2b256(tree.bytes()).toHex() to tree)
    }

    private fun actionAdapter(action: ServiceActionRecord) = contracts.adapter(actionTrees(action))

    override suspend fun execute(action: ServiceActionRecord): ServiceActionRecord {
        if (action.state == ServiceOutboxState.FAILED && action.signedJson != null) return reconcile(action)
        if (action.state == ServiceOutboxState.BROADCAST || action.state == ServiceOutboxState.SIGNED) return reconcile(action)
        if (action.state !in setOf(ServiceOutboxState.PREPARED, ServiceOutboxState.APPROVED, ServiceOutboxState.FAILED)) return action
        if (action.stateVersion != indexer.snapshot().lastHeight) return update(action.copy(state = ServiceOutboxState.CANCELLED, error = "stale_state", updatedAt = now()))
        return try {
            verify(action)
            var current = update(action.copy(state = ServiceOutboxState.APPROVED, error = null, updatedAt = now()))
            val unsigned = RosenAppkitTransactionBuilder(actionAdapter(current), networkType, changeAddress)
                .build(current.transaction, ServiceTransactionSupport.contextTypes(current))
            val signed = ColdErgoClient(networkType, rosenColdParameters(networkType)).execute { context ->
                context.newProverBuilder().withDLogSecret(secret).build().sign(unsigned)
            }
            val signedJson = normalizedSignedJson(signed.toJson(true), current)
            current = update(current.copy(
                state = ServiceOutboxState.SIGNED, signedBytes = signed.toBytes().toHex(), signedJson = signedJson,
                broadcastId = signed.id, updatedAt = now(),
            ))
            val nodeId = node.submitTransaction(signedJson)
            require(nodeId == signed.id) { "node returned a different transaction id" }
            update(current.copy(state = ServiceOutboxState.BROADCAST, error = null, updatedAt = now()))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            update(store.action(action.id)!!.copy(state = ServiceOutboxState.FAILED, error = error.message?.take(500) ?: "execution_failed", updatedAt = now()))
        }
    }

    override suspend fun reconcile(action: ServiceActionRecord): ServiceActionRecord {
        val broadcastId = action.broadcastId
        // Same lock as rollbackTo: a rollback between reading the journal and writing the state would be lost.
        synchronized(store) {
            val journal = store.journalAfter(-1)
            if (broadcastId != null && journal.any { it.id == broadcastId }) {
                return update(action.copy(state = ServiceOutboxState.CONFIRMED, error = null, updatedAt = now()))
            }
            val inputIds = action.transaction.inputs.map { it.id }.toSet()
            if (inputIds.isNotEmpty() && journal.any { tx -> tx.id != broadcastId && tx.inputs.any { it.id in inputIds } }) {
                return update(action.copy(state = ServiceOutboxState.CANCELLED, error = "input_spent", updatedAt = now()))
            }
        }
        if (broadcastId == null) return execute(action)
        val confirmed = runNodeQuery { node.transactionById(broadcastId) }
        if (confirmed != null) {
            return update(action.copy(state = ServiceOutboxState.BROADCAST, error = null, updatedAt = now()))
        }
        val unconfirmed = runNodeQuery { node.getJson("/transactions/unconfirmed/byTransactionId/$broadcastId") }
        if (unconfirmed != null) {
            return update(action.copy(state = ServiceOutboxState.BROADCAST, error = null, updatedAt = now()))
        }
        val originalInputAvailable = action.transaction.inputs.firstOrNull()?.let { input ->
            runNodeQuery { node.utxoBoxById(input.id) } != null
        } ?: false
        if (action.stateVersion < indexer.snapshot().lastHeight && originalInputAvailable) {
            return update(action.copy(state = ServiceOutboxState.REORGED, error = "not_on_canonical_chain", updatedAt = now()))
        }
        if (action.state == ServiceOutboxState.FAILED && hasRolledBackInput(action)) {
            return update(action.copy(state = ServiceOutboxState.REORGED, error = "not_on_canonical_chain", updatedAt = now()))
        }
        val signedJson = action.signedJson ?: return execute(action)
        return try {
            val nodeId = node.submitTransaction(signedJson)
            require(nodeId == broadcastId) { "node returned a different transaction id" }
            update(action.copy(state = ServiceOutboxState.BROADCAST, error = null, updatedAt = now()))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            update(action.copy(state = ServiceOutboxState.FAILED, error = error.message?.take(500) ?: "reconciliation_failed", updatedAt = now()))
        }
    }

    /**
     * Checks for a missing non-funding input when the cursor matches the sampled node tip.
     * Assumes complete journal coverage from the first transaction height.
     * The parent transaction can still return later.
     */
    private suspend fun hasRolledBackInput(action: ServiceActionRecord): Boolean {
        val tip = runNodeQuery { node.bestFullHeaderId() } ?: return false
        val fundingScriptHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()
        return synchronized(store) {
            val journal = store.journalAfter(-1)
            val firstHeight = journal.firstOrNull()?.height
            firstHeight != null && store.cursorHeaderId() == tip && action.transaction.inputs.any { input ->
                input.scriptHash != fundingScriptHash && input.creationHeight >= firstHeight &&
                    journal.none { tx -> tx.outputs.any { it.id == input.id } }
            }
        }
    }

    private suspend inline fun <T> runNodeQuery(block: suspend () -> T): T? = try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        null
    }

    private fun verify(action: ServiceActionRecord) {
        val types = ServiceTransactionSupport.contextTypes(action)
        val adapter = actionAdapter(action)
        val inputs = adapter.boxes(action.transaction.inputs)
        val dataInputs = adapter.boxes(action.transaction.dataInputs)
        val outputs = adapter.candidates(action.transaction.outputs)
        val checks = when (action.type) {
            ServiceActionType.COMMIT -> listOf(contracts.vaultTree to 0)
            ServiceActionType.SOURCE_REPORT, ServiceActionType.OPEN_DISPUTE, ServiceActionType.SOURCE_DISPUTE_REPORT -> listOf(contracts.dealTree to 0)
            ServiceActionType.FINALIZE_DISPUTE -> listOf(contracts.disputeTree to 0)
            ServiceActionType.SERVICE_MERGE, ServiceActionType.NO_DEAL_MERGE, ServiceActionType.USER_PAYOUT ->
                listOf(contracts.vaultTree to 0, contracts.dealTree to 1)
        }
        checks.forEach { (tree, selfIndex) ->
            val extension = adapter.extendedInputs(action.transaction, types)[selfIndex].extension()
            val unsigned = SigmaBridge.unsignedTxWithExt(inputs, dataInputs, outputs, extension, selfIndex)
            val generator = SigmaBridge.groupElement(SigmaBridge.ecp(SigmaBridge.dlogRandom()))
            val preHeader = TestPreHeader(System.currentTimeMillis(), action.transaction.height, generator)
            val context = SigmaBridge.contextWithPreHeader(
                preHeader, SigmaBridge.indexedSeq(inputs), SigmaBridge.indexedSeq(dataInputs), unsigned, selfIndex, extension, 3,
            )
            val result = ProverResult(SigmaBridge.proverResultEmpty().proof(), extension)
            val valid = SigmaBridge.verify(tree, context, result, unsigned.messageToSign())
            require(valid) { "contract verification failed at input $selfIndex: ${SigmaBridge.verifyDetail(tree, context, result, unsigned.messageToSign())}" }
        }
    }

    private fun normalizedSignedJson(json: String, action: ServiceActionRecord): String {
        val signed = Json.parseToJsonElement(json).jsonObject
        val trees = contracts.trees(actionTrees(action))
        val outputs = signed.getValue("outputs").jsonArray.mapIndexed { index, element ->
            val tree = trees.getValue(action.transaction.outputs[index].scriptHash)
            JsonObject(element.jsonObject + mapOf("ergoTree" to JsonPrimitive(tree.bytes().toHex())))
        }
        val inputs = signed.getValue("inputs").jsonArray.mapIndexed { index, element ->
            JsonObject(element.jsonObject + mapOf("boxId" to JsonPrimitive(action.transaction.inputs[index].id)))
        }
        return JsonObject(signed + mapOf("inputs" to JsonArray(inputs), "outputs" to JsonArray(outputs))).toString()
    }

    private fun update(action: ServiceActionRecord): ServiceActionRecord {
        store.updateAction(action)
        return action
    }

    private fun now() = System.currentTimeMillis() / 1000
}
