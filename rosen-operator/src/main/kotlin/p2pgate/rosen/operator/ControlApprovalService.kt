package p2pgate.rosen.operator

import java.security.SecureRandom
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.hexToBytes

class ControlApprovalService(
    private val store: OperatorStore,
    private val expirySeconds: Long,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    fun prepareResume(stateVersion: Int): ControlApproval {
        val id = ByteArray(16).also(random::nextBytes).toHex()
        val now = clockSeconds()
        val approval = ControlApproval(
            id, ControlApprovalKind.RESUME_AUTOMATION,
            requestHash = Blake2b256.digest("resume".encodeToByteArray(), id.hexToBytes(), stateVersion.toString().encodeToByteArray()).toHex(),
            stateVersion = stateVersion, expiresAt = now + expirySeconds, createdAt = now,
        )
        store.insertControlApproval(approval)
        return approval
    }

    fun execute(id: String, expectedHash: String, expectedStateVersion: Int): ControlApproval {
        val approval = store.findControlApproval(id) ?: error("unknown control approval")
        require(!approval.executed && !approval.cancelled) { "control approval is no longer active" }
        require(approval.requestHash == expectedHash) { "control approval hash does not match" }
        require(approval.stateVersion == expectedStateVersion) { "chain state changed since preparation" }
        require(approval.expiresAt > clockSeconds()) { "control approval expired" }
        val executed = approval.copy(executed = true)
        store.updateControlApproval(executed)
        return executed
    }

    fun cancel(id: String, expectedHash: String): ControlApproval {
        val approval = store.findControlApproval(id) ?: error("unknown control approval")
        require(!approval.executed && !approval.cancelled) { "control approval is no longer active" }
        require(approval.requestHash == expectedHash) { "control approval hash does not match" }
        val cancelled = approval.copy(cancelled = true)
        store.updateControlApproval(cancelled)
        return cancelled
    }

    private companion object {
        val random = SecureRandom()
    }
}
