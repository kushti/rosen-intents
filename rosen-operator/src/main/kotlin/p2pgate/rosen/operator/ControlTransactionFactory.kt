package p2pgate.rosen.operator

import java.nio.ByteBuffer
import java.security.SecureRandom
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.DissolveStamp
import p2pgate.rosen.offchain.nostr.QuorumStamp

fun interface FundingProvider {
    suspend fun fundingBox(minimumNanoErg: Long): RosenBox
}

fun interface EvidencePolicy {
    suspend fun requireCurrent(dealId: String, reportKind: Int, eventDigest: ByteArray)
}

/** Builds transactions for the block after [stateVersion], the height of the last synchronized block. */
interface ControlTransactionFactory {
    suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int): ChainTransaction
    suspend fun vote(dealId: String, reportKind: Int, eventDigest: ByteArray, stateVersion: Int): ChainTransaction
    suspend fun finalizeDispute(dealId: String, reportKind: Int, paidDigest: ByteArray?, stateVersion: Int): ChainTransaction
    suspend fun dissolveStamp(stateVersion: Int): DissolveStamp
    suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int): ChainTransaction
}

class DefaultControlTransactionFactory(
    private val indexer: RosenIndexer,
    private val poolId: String,
    private val operatorIndex: Int,
    private val funding: FundingProvider,
    private val evidencePolicy: EvidencePolicy,
    private val avlRegistry: PoolAvlRegistry,
    private val operatorSecret: java.math.BigInteger,
    private val minerFeeNanoErg: Long = 1_000_000L,
) : ControlTransactionFactory {
    override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        require(reportKind == 0 || reportKind == 1) { "invalid reportKind" }
        val deal = indexer.trackedDeal(dealId)?.box ?: error("untracked deal")
        val pool = indexer.pools[deal.byteLists(6)[if (reportKind == 0) 1 else 2].toHex()] ?: error("untracked pool")
        require(pool.box.token(0).id == poolId) { "dispute belongs to another pool" }
        val origin = deal.originId()
        val key = deal.byteLists(6)[0] + ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
        val helper = avlRegistry.helper(poolId)
        val existing = helper.lookupValue(key)
        val treeMode = if (existing == null) 0 else 1
        if (treeMode == 1) require(existing.contentEquals(origin)) { "pool tree contains a different origin" }
        if (treeMode == 0) helper.insert(key, origin)
        val proof = helper.proof()
        val updatedTree = if (treeMode == 0) helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())) else helper.tree()
        val fundingBox = fundingBox()
        val transaction = RosenTransactionFactory.openDispute(
            indexer, deal, fundingBox, reportKind, SigmaBridge.avlDigest(updatedTree), proof, treeMode,
            transactionId("open", dealId), stateVersion + 1,
        )
        return withFeeAndChange(transaction, fundingBox)
    }

    override suspend fun vote(dealId: String, reportKind: Int, eventDigest: ByteArray, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        require(eventDigest.size == 32) { "eventDigest must be 32 bytes" }
        evidencePolicy.requireCurrent(dealId, reportKind, eventDigest)
        val dispute = dispute(dealId, reportKind)
        require(dispute.longs(6)[3] == 0L && stateVersion < dispute.longs(6)[1]) { "dispute is not open for voting" }
        val pool = indexer.pools[dispute.byteLists(7)[0].toHex()] ?: error("untracked pool")
        require(pool.box.token(0).id == poolId) { "dispute belongs to another pool" }
        val permit = pool.permits[operatorIndex] ?: error("operator permit is not tracked")
        val fundingBox = fundingBox()
        val transaction = RosenTransactionFactory.vote(indexer, dispute, permit, eventDigest, transactionId("vote", dealId), stateVersion + 1)
        return withFeeAndChange(transaction + fundingBox, fundingBox)
    }

    override suspend fun finalizeDispute(dealId: String, reportKind: Int, paidDigest: ByteArray?, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        val dispute = dispute(dealId, reportKind)
        require(dispute.longs(6)[3] == 0L) { "dispute is already finalized" }
        if (paidDigest != null) {
            require(paidDigest.size == 32 && dispute.byteLists(8).count { it.contentEquals(paidDigest) } >= 5) { "paid digest has no quorum" }
        } else {
            require(stateVersion >= dispute.longs(6)[1]) { "voting deadline has not passed" }
            require(dispute.byteLists(8).none { candidate -> candidate.isNotEmpty() && dispute.byteLists(8).count { it.contentEquals(candidate) } >= 5 }) { "a digest has quorum" }
        }
        val fundingBox = fundingBox()
        val transaction = RosenTransactionFactory.finalizeDispute(indexer, dispute, paidDigest, transactionId("finalize", dealId), stateVersion + 1)
        return withFeeAndChange(transaction + fundingBox, fundingBox)
    }

    override suspend fun dissolveStamp(stateVersion: Int): DissolveStamp {
        val pool = currentPool(stateVersion)
        val key = pool.box.byteLists(4)[operatorIndex]
        require(key.contentEquals(RosenSchnorr.publicKey(operatorSecret))) { "operator key does not match registered pool slot" }
        val trackerId = pool.box.id.hexToBytes()
        require(trackerId.size == 32) { "tracker box id must be 32 bytes" }
        val signature = RosenSchnorr.sign(operatorSecret, RosenProtocol.dissolveMessage(poolId.hexToBytes(), trackerId))
        return DissolveStamp(
            indexer.manifest.deploymentId.toHex(), poolId, pool.box.id, operatorIndex, signature.toHex(),
        )
    }

    override suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int): ChainTransaction {
        val pool = currentPool(stateVersion)
        val tracker = pool.box
        require(stamps.size == 5 && stamps.distinctBy { it.operatorIndex }.size == 5) {
            "dissolution requires five distinct operator stamps"
        }
        val message = RosenProtocol.dissolveMessage(poolId.hexToBytes(), tracker.id.hexToBytes())
        val sorted = stamps.sortedBy { it.operatorIndex }
        sorted.forEach { stamp ->
            require(stamp.deploymentId == indexer.manifest.deploymentId.toHex()) { "wrong dissolution deployment" }
            require(stamp.poolId == poolId && stamp.trackerBoxId == tracker.id) { "dissolution stamp does not match current tracker" }
            val key = tracker.byteLists(4).getOrNull(stamp.operatorIndex) ?: error("invalid dissolution operator index")
            require(RosenSchnorr.verify(key, message, stamp.signature.hexToBytes())) { "invalid dissolution signature" }
        }
        val quorum = QuorumStamp(
            ByteArray(5) { sorted[it].operatorIndex.toByte() },
            sorted.map { it.signature.hexToBytes() },
        )
        val quorumId = Blake2b256.digest(quorum.indices, *quorum.signatures.toTypedArray()).toHex()
        val fundingBox = fundingBox()
        val transaction = RosenTransactionFactory.dissolvePool(
            indexer, poolId, fundingBox, quorum,
            "operator:dissolve:$poolId:${tracker.id}:$quorumId", stateVersion + 1,
        )
        return withFeeAndChange(transaction, fundingBox)
    }

    private fun currentPool(stateVersion: Int): TrackedPool {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        require(poolId !in indexer.dissolvedPools) { "pool is already dissolved" }
        val pool = indexer.pools[poolId] ?: error("untracked pool")
        require(pool.formed) { "pool must be formed before dissolution" }
        require(pool.box.token(0).id == poolId) { "wrong configured pool" }
        return pool
    }

    /** A deal has at most one dispute of each report kind. */
    private fun dispute(dealId: String, reportKind: Int): RosenBox = indexer.disputes.values.firstOrNull {
        it.box.byteLists(7)[1].toHex() == dealId && it.box.longs(6)[2] == reportKind.toLong()
    }?.box ?: error("untracked dispute")

    /** The change of the funding box must stay above the minimum box value of the node. */
    private suspend fun fundingBox(): RosenBox = funding.fundingBox(2 * minerFeeNanoErg)

    private fun withFeeAndChange(transaction: ChainTransaction, funding: RosenBox): ChainTransaction {
        val change = transaction.inputs.sumOf { it.value } - transaction.outputs.sumOf { it.value } - minerFeeNanoErg
        require(change > 0) { "funding input is insufficient" }
        val minerFee = RosenLiveTransactionSupport.minerFeeBox(transaction.id, transaction.height).copy(value = minerFeeNanoErg)
        val output = RosenBox("${transaction.id}:change", funding.scriptHash, change, transaction.height, emptyList(), emptyMap(), transaction.id)
        return transaction.copy(outputs = transaction.outputs + minerFee + output)
    }

    private fun transactionId(kind: String, objectId: String): String =
        "operator:$kind:$objectId:${ByteArray(8).also(random::nextBytes).toHex()}"

    private companion object {
        val random = SecureRandom()
    }
}

private operator fun ChainTransaction.plus(funding: RosenBox): ChainTransaction = copy(inputs = inputs + funding)
