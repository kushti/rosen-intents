package p2pgate.rosen.operator

import p2pgate.monero.verifier.MoneroDaemonRpc
import p2pgate.monero.verifier.RosenWatchStatus
import p2pgate.monero.verifier.RosenWatchStore
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenNodeChainGateway
import p2pgate.rosen.offchain.toHex
class MoneroEvidencePolicy(
    private val store: RosenWatchStore,
    private val daemon: MoneroDaemonRpc,
) : EvidencePolicy {
    override suspend fun requireCurrent(dealId: String, reportKind: Int, eventDigest: ByteArray) {
        val watch = store.find(dealId, reportKind) ?: error("payment evidence is not registered")
        require(watch.status == RosenWatchStatus.SIGNED && watch.eventDigest == eventDigest.toHex()) { "payment evidence is not signed for this digest" }
        val inclusionHeight = watch.inclusionHeight ?: error("payment has no inclusion height")
        val inclusionHash = watch.inclusionBlockHash ?: error("payment has no inclusion hash")
        val canonical = runCatching { daemon.getBlockHeaderByHeight(inclusionHeight).hash }.getOrElse { error("Monero daemon is unavailable") }
        require(canonical == inclusionHash) { "payment evidence was reorged" }
        require(daemon.getInfo().height - inclusionHeight >= watch.minConfirmations) { "payment evidence has insufficient confirmations" }
    }
}

class NodeFundingProvider(
    private val chain: RosenNodeChainGateway,
    private val address: String,
) : FundingProvider {
    override suspend fun fundingBox(minimumNanoErg: Long) = chain.fundingBox(address, minimumNanoErg)
}
