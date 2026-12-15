package p2pgate.rosen.operator

import java.nio.ByteBuffer
import java.security.SecureRandom
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.offchain.*

fun interface FundingProvider {
    suspend fun fundingBox(minimumNanoErg: Long): RosenBox
}

fun interface EvidencePolicy {
    suspend fun requireCurrent(dealId: String, eventDigest: ByteArray)
}

interface ControlTransactionFactory {
    suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int): ChainTransaction
    suspend fun vote(dealId: String, eventDigest: ByteArray, stateVersion: Int): ChainTransaction
    suspend fun finalizeDispute(dealId: String, paidDigest: ByteArray?, stateVersion: Int): ChainTransaction
    suspend fun topUp(amountNanoErg: Long, stateVersion: Int): ChainTransaction
}

class DefaultControlTransactionFactory(
    private val indexer: RosenIndexer,
    private val poolId: String,
    private val operatorIndex: Int,
    private val funding: FundingProvider,
    private val evidencePolicy: EvidencePolicy,
    private val avlRegistry: PoolAvlRegistry,
    private val minerFeeNanoErg: Long = 1_000_000L,
) : ControlTransactionFactory {
    override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        require(reportKind == 0 || reportKind == 1) { "invalid reportKind" }
        val deal = indexer.deals[dealId]?.box ?: error("untracked deal")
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
        val fundingBox = funding.fundingBox(minerFeeNanoErg)
        val transaction = RosenTransactionFactory.openDispute(
            indexer, deal, fundingBox, reportKind, SigmaBridge.avlDigest(updatedTree), proof, treeMode,
            transactionId("open", dealId), stateVersion,
        )
        return withChange(transaction, fundingBox, minerFeeNanoErg)
    }

    override suspend fun vote(dealId: String, eventDigest: ByteArray, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        require(eventDigest.size == 32) { "eventDigest must be 32 bytes" }
        evidencePolicy.requireCurrent(dealId, eventDigest)
        val dispute = dispute(dealId)
        require(dispute.longs(6)[3] == 0L && stateVersion <= dispute.longs(6)[1]) { "dispute is not open for voting" }
        val pool = indexer.pools[dispute.byteLists(7)[0].toHex()] ?: error("untracked pool")
        require(pool.box.token(0).id == poolId) { "dispute belongs to another pool" }
        val permit = pool.permits[operatorIndex] ?: error("operator permit is not tracked")
        val fundingBox = funding.fundingBox(minerFeeNanoErg)
        val transaction = RosenTransactionFactory.vote(indexer, dispute, permit, eventDigest, transactionId("vote", dealId), stateVersion)
        return withChange(transaction + fundingBox, fundingBox, minerFeeNanoErg)
    }

    override suspend fun finalizeDispute(dealId: String, paidDigest: ByteArray?, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        val dispute = dispute(dealId)
        require(dispute.longs(6)[3] == 0L) { "dispute is already finalized" }
        if (paidDigest != null) {
            require(paidDigest.size == 32 && dispute.byteLists(8).count { it.contentEquals(paidDigest) } >= 5) { "paid digest has no quorum" }
        } else {
            require(stateVersion > dispute.longs(6)[1]) { "voting deadline has not passed" }
            require(dispute.byteLists(8).none { candidate -> candidate.isNotEmpty() && dispute.byteLists(8).count { it.contentEquals(candidate) } >= 5 }) { "a digest has quorum" }
        }
        val fundingBox = funding.fundingBox(minerFeeNanoErg)
        val transaction = RosenTransactionFactory.finalizeDispute(indexer, dispute, paidDigest, transactionId("finalize", dealId), stateVersion)
        return withChange(transaction + fundingBox, fundingBox, minerFeeNanoErg)
    }

    override suspend fun topUp(amountNanoErg: Long, stateVersion: Int): ChainTransaction {
        require(stateVersion == indexer.snapshot().lastHeight) { "chain state changed since preparation" }
        val pool = indexer.pools[poolId] ?: error("untracked pool")
        val fundingBox = funding.fundingBox(amountNanoErg + minerFeeNanoErg)
        val transaction = RosenTransactionFactory.topUpPool(indexer, pool, fundingBox, amountNanoErg, transactionId("topup", poolId), stateVersion)
        return withChange(transaction, fundingBox, amountNanoErg + minerFeeNanoErg)
    }

    private fun dispute(dealId: String): RosenBox = indexer.disputes.values.firstOrNull {
        it.box.byteLists(7)[1].toHex() == dealId
    }?.box ?: error("untracked dispute")

    private fun withChange(transaction: ChainTransaction, funding: RosenBox, consumedNanoErg: Long): ChainTransaction {
        val change = funding.value - consumedNanoErg
        require(change >= 0) { "funding input is insufficient" }
        val output = RosenBox("${transaction.id}:change", funding.scriptHash, change, transaction.height, emptyList(), emptyMap(), transaction.id)
        return transaction.copy(outputs = transaction.outputs + output)
    }

    private fun transactionId(kind: String, objectId: String): String =
        "operator:$kind:$objectId:${ByteArray(8).also(random::nextBytes).toHex()}"

    private companion object {
        val random = SecureRandom()
    }
}

private operator fun ChainTransaction.plus(funding: RosenBox): ChainTransaction = copy(inputs = inputs + funding)
