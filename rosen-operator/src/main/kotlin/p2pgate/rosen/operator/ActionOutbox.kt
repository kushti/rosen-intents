package p2pgate.rosen.operator

import java.security.SecureRandom
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.toHex

class ActionOutbox(
    private val store: OperatorStore,
    private val approvalExpirySeconds: Long,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    fun prepare(type: OperatorActionType, transaction: ChainTransaction, stateVersion: Int, idempotencyKey: String? = null): ActionRecord {
        val payload = OperatorStateCodec.encodeTransaction(transaction).encodeToByteArray()
        val requestHash = Blake2b256.digest(payload).toHex()
        val id = idempotencyKey?.let { actionId(type, it) } ?: ByteArray(16).also(random::nextBytes).toHex()
        store.findAction(id)?.let { existing ->
            require(existing.requestHash == requestHash) { "idempotency key was reused with different content" }
            return existing
        }
        requireFreeInputs(transaction)
        val now = clockSeconds()
        val action = ActionRecord(
            id, type, OutboxState.PREPARED, transaction, requestHash, stateVersion,
            expiresAt = now + approvalExpirySeconds, createdAt = now, updatedAt = now,
        )
        store.insertAction(action)
        return action
    }

    fun find(type: OperatorActionType, idempotencyKey: String): ActionRecord? = store.findAction(actionId(type, idempotencyKey))

    @Synchronized
    fun approve(id: String, expectedHash: String, expectedStateVersion: Int): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.PREPARED) { "action is not prepared" }
        require(action.requestHash == expectedHash) { "prepared action hash does not match" }
        require(action.stateVersion == expectedStateVersion) { "chain state changed since preparation" }
        require(action.expiresAt > clockSeconds()) { "prepared action expired" }
        return update(action.copy(state = OutboxState.APPROVED, updatedAt = clockSeconds()))
    }

    @Synchronized
    fun markSigned(id: String, signedBytes: String, signedJson: String, broadcastId: String): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.APPROVED) { "action is not approved" }
        require(signedBytes.isNotBlank() && signedJson.isNotBlank() && broadcastId.isNotBlank()) { "signed transaction and id are required" }
        return update(action.copy(state = OutboxState.SIGNED, signedBytes = signedBytes, signedJson = signedJson, broadcastId = broadcastId, updatedAt = clockSeconds()))
    }

    fun markBroadcast(id: String, broadcastId: String): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.SIGNED || action.state == OutboxState.BROADCAST || action.state == OutboxState.FAILED) { "action has not been signed" }
        require(action.broadcastId == broadcastId) { "broadcast id does not match signed transaction" }
        return update(action.copy(state = OutboxState.BROADCAST, error = null, updatedAt = clockSeconds()))
    }

    fun markConfirmed(id: String): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.SIGNED || action.state == OutboxState.BROADCAST) { "action has not been signed" }
        return update(action.copy(state = OutboxState.CONFIRMED, error = null, updatedAt = clockSeconds()))
    }

    fun markFailed(id: String, reason: String): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.FAILED || action.state !in terminalStates) { "action is already terminal" }
        return update(action.copy(state = OutboxState.FAILED, error = reason.take(500), updatedAt = clockSeconds()))
    }

    fun markReorged(id: String): ActionRecord {
        val action = required(id)
        require(action.state == OutboxState.BROADCAST) { "only a broadcast action can be reorged" }
        return update(action.copy(state = OutboxState.REORGED, updatedAt = clockSeconds()))
    }

    @Synchronized
    fun cancel(id: String, expectedHash: String): ActionRecord {
        val action = required(id)
        require(action.requestHash == expectedHash) { "prepared action hash does not match" }
        require(action.state == OutboxState.PREPARED || action.state == OutboxState.APPROVED) { "only an unbroadcast action can be cancelled" }
        return update(action.copy(state = OutboxState.CANCELLED, updatedAt = clockSeconds()))
    }

    /** Cancels prepared actions that can no longer be approved, so that they release their boxes. */
    @Synchronized
    fun cancelExpired() {
        val now = clockSeconds()
        store.unsettledActions().filter { it.state == OutboxState.PREPARED && it.expiresAt <= now }
            .forEach { update(it.copy(state = OutboxState.CANCELLED, updatedAt = now)) }
    }

    fun signedJsonForRetry(id: String): String {
        val action = required(id)
        require(action.state == OutboxState.BROADCAST || action.state == OutboxState.FAILED) { "action cannot retry broadcast" }
        if (action.state == OutboxState.FAILED) requireFreeInputs(action.transaction)
        return action.signedJson ?: error("action has no signed transaction JSON")
    }

    private fun requireFreeInputs(transaction: ChainTransaction) {
        val conflicts = store.conflictingActiveInputs(transaction.inputs.map { it.id }.toSet())
        require(conflicts.isEmpty()) { "active action already uses input boxes: ${conflicts.sorted()}" }
    }

    private fun actionId(type: OperatorActionType, idempotencyKey: String) =
        Blake2b256.digest(type.name.encodeToByteArray(), idempotencyKey.encodeToByteArray()).toHex()
    private fun required(id: String) = store.findAction(id) ?: error("unknown action $id")
    private fun update(action: ActionRecord): ActionRecord {
        store.updateAction(action)
        return action
    }

    private companion object {
        val random = SecureRandom()
        val terminalStates = setOf(OutboxState.CONFIRMED, OutboxState.FAILED, OutboxState.REORGED, OutboxState.CANCELLED)
    }
}
