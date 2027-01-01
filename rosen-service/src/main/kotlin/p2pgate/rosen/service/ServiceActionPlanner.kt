package p2pgate.rosen.service

import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.offchain.BytesValue
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.ReportHeightPolicy
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.RosenStateCodec
import p2pgate.rosen.offchain.RosenTransactionFactory
import p2pgate.rosen.offchain.PoolAvlRegistry
import p2pgate.rosen.offchain.VaultAvlRegistry
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.QuorumStamp
import p2pgate.rosen.offchain.originId
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.offchain.trackedDeal

class ServiceActionPlanner(
    private val store: ServiceStore,
    private val indexer: RosenIndexer,
    private val poolAvl: PoolAvlRegistry,
    private val vaultAvl: VaultAvlRegistry,
    private val funding: ServiceFundingProvider,
    private val executor: ServiceTransactionExecutor,
    private val evidence: EvidenceCoordinator,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val minerFeeNanoErg: Long = 1_000_000L,
) {
    suspend fun commitReady(dealId: String): ServiceActionRecord? {
        if (terminalDeal(dealId)) return null
        store.actions(dealId).firstOrNull { it.type == ServiceActionType.COMMIT && it.state !in terminalStates }?.let { return it }
        if (indexer.trackedDeal(dealId) != null) return null
        val record = store.deal(dealId) ?: return null
        val terms = terms(record)
        val vault = indexer.vaults[terms.vaultId.toHex()]?.box ?: error("untracked vault")
        val attestationId = vault.bytes(9).toHex()
        val pool = indexer.pools[attestationId]?.takeIf { it.formed } ?: error("untracked attestation pool")
        val stamps = store.preDealStamps(dealId).map { it.stamp }.filter {
            it.deploymentId == indexer.manifest.deploymentId.toHex() && it.poolId == attestationId && it.vaultId == terms.vaultId.toHex() && it.nonce == terms.nonce.toString() &&
                it.expiry.toLongOrNull()?.let { expiry -> expiry > clockSeconds() } == true && validPreDeal(it, pool.box.byteLists(4), attestationId)
        }.distinctBy { it.operatorIndex }.sortedBy { it.operatorIndex }.take(5)
        if (stamps.size < 5) return null
        val quorum = QuorumStamp(ByteArray(5) { stamps[it].operatorIndex.toByte() }, stamps.map { it.signature.hexToBytes() })
        val stateVersion = indexer.snapshot().lastHeight
        require(terms.nonce == vault.long(6) + 1) { "vault nonce changed" }
        try {
            val update = vaultAvl.prepareCommit(vault, terms)
            val height = maxOf(stateVersion + 1, vault.creationHeight)
            val base = RosenTransactionFactory.commit(
                indexer, terms, record.serviceSignature.hexToBytes(), quorum, update.digest, update.proof,
                "service:commit:$dealId:$stateVersion", height,
            )
            val transaction = fund(base)
            return submit(ServiceActionType.COMMIT, dealId, transaction, stateVersion)
        } catch (error: Throwable) {
            vaultAvl.rebuild(store.journalAfter(-1))
            throw error
        }
    }

    suspend fun paymentReady(dealId: String, reportKind: Int, eventDigest: String, reportHeight: Long): ServiceActionRecord? {
        val sourceDispute = if (reportKind == 0) dispute(dealId, 0) else null
        val expectedType = when {
            reportKind == 0 && sourceDispute != null -> ServiceActionType.SOURCE_DISPUTE_REPORT
            reportKind == 0 -> ServiceActionType.SOURCE_REPORT
            else -> ServiceActionType.SERVICE_MERGE
        }
        store.actions(dealId).firstOrNull { it.type == expectedType && it.state !in terminalStates }?.let { return it }
        val deal = indexer.trackedDeal(dealId)?.box ?: return null
        val expectedState = if (reportKind == 0) 0L else 1L
        if (deal.longs(7)[3] != expectedState) return null
        val stateVersion = indexer.snapshot().lastHeight
        if (!ReportHeightPolicy.acceptable(reportHeight, stateVersion.toLong(), deal.longs(7)[2])) return null
        val poolId = deal.byteLists(6)[if (reportKind == 0) 1 else 2].toHex()
        val pool = indexer.pools[poolId]?.takeIf { it.formed } ?: error("untracked payment pool")
        val stamps = store.paymentStamps(dealId, reportKind, eventDigest, reportHeight).map { it.stamp }.filter {
            it.deploymentId == indexer.manifest.deploymentId.toHex() && it.poolId == poolId && validPayment(it, pool.box.byteLists(4), poolId)
        }.distinctBy { it.operatorIndex }.sortedBy { it.operatorIndex }.take(5)
        if (stamps.size < 5 || stamps.any { !evidence.isCurrent(it) }) return null
        if (reportKind == 1) require(sourceEvidenceCurrent(dealId)) { "source evidence is not current" }
        val quorum = QuorumStamp(ByteArray(5) { stamps[it].operatorIndex.toByte() }, stamps.map { it.signature.hexToBytes() })
        val height = maxOf(stateVersion + 1, deal.creationHeight)
        val base = if (reportKind == 0) {
            if (sourceDispute != null) {
                require(sourceDispute.longs(6)[3] == 1L && sourceDispute.bytes(9).toHex() == eventDigest) { "source dispute is not paid for this digest" }
                RosenTransactionFactory.sourceDisputeReport(indexer, deal, sourceDispute, fundingPlaceholder(), "service:source-dispute:$dealId:$stateVersion", height)
            } else {
                RosenTransactionFactory.sourceReport(
                    indexer, deal, fundingPlaceholder(), eventDigest.hexToBytes(), reportHeight, quorum,
                    "service:source:$dealId:$stateVersion", height,
                )
            }
        } else {
            val destinationDispute = dispute(dealId, 1)
            if (destinationDispute != null) {
                require(destinationDispute.longs(6)[3] == 1L && destinationDispute.bytes(9).toHex() == eventDigest) { "destination dispute is not paid for this digest" }
                RosenTransactionFactory.serviceMergeDispute(indexer, deal, destinationDispute, fundingPlaceholder(), "service:merge:$dealId:$stateVersion", height)
            } else {
                RosenTransactionFactory.serviceMerge(
                    indexer, deal, fundingPlaceholder(), eventDigest.hexToBytes(), reportHeight, quorum,
                    "service:merge:$dealId:$stateVersion", height,
                )
            }
        }
        val funded = replaceFunding(base)
        return submit(expectedType, dealId, funded, stateVersion, reportKind, eventDigest)
    }

    suspend fun request(record: DealRecord, request: DealActionBody): ServiceActionRecord {
        val type = ServiceActionType.valueOf(request.action)
        return when (type) {
            ServiceActionType.COMMIT -> commitReady(record.dealId) ?: error("pre-deal quorum is not ready")
            ServiceActionType.SOURCE_REPORT -> directPayment(record.dealId, 0, request.paidDigest)
            ServiceActionType.SERVICE_MERGE -> if (disputePaid(record.dealId)) disputeMerge(record.dealId) else directPayment(record.dealId, 1, request.paidDigest)
            ServiceActionType.OPEN_DISPUTE -> openDispute(record.dealId, request.reportKind ?: error("reportKind is required"))
            ServiceActionType.FINALIZE_DISPUTE -> finalizeDispute(record.dealId, request.paidDigest)
            ServiceActionType.SOURCE_DISPUTE_REPORT -> sourceDisputeReport(record.dealId)
            ServiceActionType.NO_DEAL_MERGE -> noDealMerge(record.dealId)
            ServiceActionType.USER_PAYOUT -> userPayout(record.dealId)
        }
    }

    fun nextActions(record: DealRecord): List<String> {
        val dealId = record.dealId
        if (terminalDeal(dealId)) return emptyList()
        val deal = indexer.trackedDeal(dealId)?.box ?: return if (store.preDealStamps(dealId).size >= 5) listOf("COMMIT") else emptyList()
        val height = indexer.snapshot().lastHeight + 1L
        val status = deal.longs(7)[3]
        val result = mutableListOf<String>()
        if (status == 0L) {
            if (store.paymentStamps(dealId, 0).isNotEmpty()) result += "SOURCE_REPORT"
            if (height >= deal.longs(7)[2] + indexer.manifest.timing.sourceDisputeOpenDelay && height <= deal.longs(7)[2] + indexer.manifest.timing.sourceTimeout && dispute(dealId, 0) == null) result += "OPEN_DISPUTE:0"
            if (height > deal.longs(7)[2] + indexer.manifest.timing.sourceTimeout && dispute(dealId, 0)?.let { it.longs(6)[3] == 2L } != false) result += "NO_DEAL_MERGE"
        } else if (status == 1L) {
            if (store.paymentStamps(dealId, 1).isNotEmpty() || disputePaid(dealId)) result += "SERVICE_MERGE"
            if (height <= deal.longs(7)[4] && dispute(dealId, 1) == null) result += "OPEN_DISPUTE:1"
            if (height > deal.longs(7)[4] && dispute(dealId, 1)?.let { it.longs(6)[3] == 2L } != false) result += "USER_PAYOUT"
        }
        val open = indexer.disputes.values.firstOrNull { it.box.byteLists(7)[1].toHex() == dealId && it.box.longs(6)[3] == 0L }?.box
        if (open != null) {
            if (open.byteLists(8).filter { it.isNotEmpty() }.groupingBy { it.toHex() }.eachCount().any { it.value >= 5 } || height > open.longs(6)[1]) {
                result += "FINALIZE_DISPUTE"
            }
        }
        if (status == 0L && dispute(dealId, 0)?.longs(6)?.get(3) == 1L) result += "SOURCE_DISPUTE_REPORT"
        return result.distinct()
    }

    suspend fun work() {
        store.listDeals().filterNot { terminalDeal(it.dealId) }.forEach { record ->
            runStep { commitReady(record.dealId) }
            listOf(0, 1).forEach { kind ->
                runStep {
                    store.paymentStamps(record.dealId, kind).groupBy { it.stamp.eventDigest to it.stamp.reportHeight.toLong() }
                        .filter { it.value.size >= 5 }.keys.forEach { (digest, height) ->
                            runStep { paymentReady(record.dealId, kind, digest, height) }
                        }
                }
            }
            runStep {
                nextActions(record).forEach { next ->
                    runStep {
                        when (next) {
                            "FINALIZE_DISPUTE" -> finalizeDispute(record.dealId, null)
                            "SOURCE_DISPUTE_REPORT" -> sourceDisputeReport(record.dealId)
                            "SERVICE_MERGE" -> if (disputePaid(record.dealId)) disputeMerge(record.dealId)
                            "NO_DEAL_MERGE" -> noDealMerge(record.dealId)
                            "USER_PAYOUT" -> userPayout(record.dealId)
                        }
                    }
                }
            }
        }
    }

    suspend fun recover() {
        store.actions().filter { it.state !in terminalStates }.sortedBy { it.createdAt }.forEach { action ->
            runStep { executor.reconcile(action) }
        }
    }

    private suspend fun openDispute(dealId: String, reportKind: Int): ServiceActionRecord {
        require(reportKind == 0 || reportKind == 1)
        val deal = requiredDeal(dealId)
        val height = indexer.snapshot().lastHeight + 1L
        if (reportKind == 0) {
            require(deal.longs(7)[3] == 0L && height >= deal.longs(7)[2] + indexer.manifest.timing.sourceDisputeOpenDelay && height <= deal.longs(7)[2] + indexer.manifest.timing.sourceTimeout) { "source dispute window is closed" }
        } else {
            require(deal.longs(7)[3] == 1L && height <= deal.longs(7)[4]) { "destination dispute window is closed" }
        }
        require(dispute(dealId, reportKind) == null) { "dispute already exists" }
        val poolId = deal.byteLists(6)[if (reportKind == 0) 1 else 2].toHex()
        val poolBoxId = indexer.pools[poolId]?.box?.id
        store.actions(dealId).firstOrNull {
            it.type == ServiceActionType.OPEN_DISPUTE &&
                it.reportKind == reportKind &&
                it.state !in terminalStates &&
                it.transaction.inputs.any { input -> input.id == deal.id } &&
                (poolBoxId == null || it.transaction.inputs.any { input -> input.id == poolBoxId })
        }?.let { return it }
        val helper = poolAvl.helper(poolId)
        val key = deal.byteLists(6)[0] + ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
        val origin = deal.originId()
        val existing = helper.lookupValue(key)
        val treeMode = if (existing == null) 0 else 1
        if (treeMode == 1) require(existing.contentEquals(origin)) { "pool tree contains another dispute" }
        try {
            if (treeMode == 0) helper.insert(key, origin) else helper.lookup(key)
            val proof = helper.proof()
            val updated = if (treeMode == 0) helper.tree().updateDigest(SigmaBridge.collFrom(helper.digest())) else helper.tree()
            val stateVersion = indexer.snapshot().lastHeight
            val base = RosenTransactionFactory.openDispute(
                indexer, deal, fundingPlaceholder(), reportKind, SigmaBridge.avlDigest(updated), proof, treeMode,
                "service:open:$dealId:$reportKind:$stateVersion", height.toInt(),
            )
            return submit(ServiceActionType.OPEN_DISPUTE, dealId, replaceFunding(base), stateVersion, reportKind)
        } catch (error: Throwable) {
            poolAvl.rebuild(store.journalAfter(-1))
            throw error
        }
    }

    private suspend fun finalizeDispute(dealId: String, requestedDigest: String?): ServiceActionRecord {
        val dispute = indexer.disputes.values.firstOrNull { it.box.byteLists(7)[1].toHex() == dealId }?.box ?: error("untracked dispute")
        require(dispute.longs(6)[3] == 0L) { "dispute is already finalized" }
        val reportKind = dispute.longs(6)[2].toInt()
        val height = indexer.snapshot().lastHeight + 1L
        val counts = dispute.byteLists(8).filter { it.isNotEmpty() }.groupingBy { it.toHex() }.eachCount()
        val quorumDigest = counts.entries.firstOrNull { it.value >= 5 }?.key
        val digest = requestedDigest ?: quorumDigest
        if (digest != null) {
            require((counts[digest] ?: 0) >= 5) { "paid digest has no quorum" }
            val stamp = store.paymentStamps(dealId, reportKind, digest).firstOrNull()?.stamp ?: error("paid evidence is unavailable")
            require(evidence.isCurrent(stamp)) { "paid evidence is not current" }
        } else {
            require(height > dispute.longs(6)[1]) { "voting deadline has not passed" }
        }
        store.actions(dealId).firstOrNull {
            it.type == ServiceActionType.FINALIZE_DISPUTE &&
                it.reportKind == reportKind &&
                it.paidDigest == digest &&
                it.state !in terminalStates &&
                it.transaction.inputs.any { input -> input.id == dispute.id }
        }?.let { return it }
        val stateVersion = indexer.snapshot().lastHeight
        val base = RosenTransactionFactory.finalizeDispute(indexer, dispute, digest?.hexToBytes(), "service:finalize:$dealId:$stateVersion", height.toInt())
        return submit(ServiceActionType.FINALIZE_DISPUTE, dealId, fund(base), stateVersion, reportKind, digest)
    }

    private suspend fun sourceDisputeReport(dealId: String): ServiceActionRecord {
        val deal = requiredDeal(dealId)
        val dispute = dispute(dealId, 0) ?: error("source dispute does not exist")
        require(deal.longs(7)[3] == 0L && dispute.longs(6)[3] == 1L) { "source dispute is not finalized paid" }
        val poolBoxId = indexer.pools[deal.byteLists(6)[1].toHex()]?.box?.id
        store.actions(dealId).firstOrNull {
            it.type == ServiceActionType.SOURCE_DISPUTE_REPORT &&
                it.state !in terminalStates &&
                it.transaction.inputs.any { input -> input.id == deal.id } &&
                it.transaction.inputs.any { input -> input.id == dispute.id } &&
                (poolBoxId == null || it.transaction.inputs.any { input -> input.id == poolBoxId })
        }?.let { return it }
        val stateVersion = indexer.snapshot().lastHeight
        val base = RosenTransactionFactory.sourceDisputeReport(indexer, deal, dispute, fundingPlaceholder(), "service:source-dispute:$dealId:$stateVersion", stateVersion + 1)
        return submit(ServiceActionType.SOURCE_DISPUTE_REPORT, dealId, replaceFunding(base), stateVersion, 0, dispute.bytes(9).toHex())
    }

    /** The oracles voted that the service has paid. The contract needs no payment stamps then, and the ones from before the vote are too old. */
    private suspend fun disputeMerge(dealId: String): ServiceActionRecord {
        store.actions(dealId).firstOrNull { it.type == ServiceActionType.SERVICE_MERGE && it.state !in terminalStates }?.let { return it }
        val deal = requiredDeal(dealId)
        val dispute = dispute(dealId, 1) ?: error("destination dispute does not exist")
        require(deal.longs(7)[3] == 1L && dispute.longs(6)[3] == 1L) { "destination dispute is not finalized paid" }
        val stateVersion = indexer.snapshot().lastHeight
        val base = RosenTransactionFactory.serviceMergeDispute(indexer, deal, dispute, fundingPlaceholder(), "service:merge:$dealId:$stateVersion", maxOf(stateVersion + 1, deal.creationHeight))
        return submit(ServiceActionType.SERVICE_MERGE, dealId, replaceFunding(base), stateVersion, 1, dispute.bytes(9).toHex())
    }

    private fun disputePaid(dealId: String): Boolean = dispute(dealId, 1)?.longs(6)?.get(3) == 1L

    private suspend fun noDealMerge(dealId: String): ServiceActionRecord {
        val deal = requiredDeal(dealId)
        val height = indexer.snapshot().lastHeight + 1L
        require(deal.longs(7)[3] == 0L && height > deal.longs(7)[2] + indexer.manifest.timing.sourceTimeout) { "no-deal timeout has not elapsed" }
        val sourceDispute = dispute(dealId, 0)
        if (sourceDispute != null) require(sourceDispute.longs(6)[3] == 2L) { "source dispute is not finalized not-paid" }
        val vaultBoxId = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box?.id
        store.actions(dealId).firstOrNull {
            it.type == ServiceActionType.NO_DEAL_MERGE &&
                it.state !in terminalStates &&
                it.transaction.inputs.any { input -> input.id == deal.id } &&
                (vaultBoxId == null || it.transaction.inputs.any { input -> input.id == vaultBoxId })
        }?.let { return it }
        val stateVersion = indexer.snapshot().lastHeight
        val base = RosenTransactionFactory.noDealMerge(indexer, deal, fundingPlaceholder(), "service:no-deal:$dealId:$stateVersion", height.toInt(), sourceDispute)
        return submit(ServiceActionType.NO_DEAL_MERGE, dealId, replaceFunding(base), stateVersion)
    }

    private suspend fun userPayout(dealId: String): ServiceActionRecord {
        val deal = requiredDeal(dealId)
        val height = indexer.snapshot().lastHeight + 1L
        require(deal.longs(7)[3] == 1L && height > deal.longs(7)[4]) { "service deadline has not elapsed" }
        val destinationDispute = dispute(dealId, 1)
        if (destinationDispute != null) require(destinationDispute.longs(6)[3] == 2L) { "destination dispute is not finalized not-paid" }
        val vaultBoxId = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box?.id
        store.actions(dealId).firstOrNull {
            it.type == ServiceActionType.USER_PAYOUT &&
                it.state !in terminalStates &&
                it.transaction.inputs.any { input -> input.id == deal.id } &&
                (vaultBoxId == null || it.transaction.inputs.any { input -> input.id == vaultBoxId })
        }?.let { return it }
        val stateVersion = indexer.snapshot().lastHeight
        val base = RosenTransactionFactory.userPayout(indexer, deal, fundingPlaceholder(), "service:payout:$dealId:$stateVersion", height.toInt(), destinationDispute)
        return submit(ServiceActionType.USER_PAYOUT, dealId, replaceFunding(base), stateVersion)
    }

    private suspend fun directPayment(dealId: String, reportKind: Int, digest: String?): ServiceActionRecord {
        val groups = store.paymentStamps(dealId, reportKind, digest).groupBy { it.stamp.eventDigest to it.stamp.reportHeight.toLong() }
        val ready = groups.entries.sortedByDescending { it.value.size }.firstOrNull { it.value.size >= 5 } ?: error("payment quorum is not ready")
        return paymentReady(dealId, reportKind, ready.key.first, ready.key.second) ?: error("payment evidence is stale or deal state changed")
    }

    private suspend fun sourceEvidenceCurrent(dealId: String): Boolean {
        val source = store.paymentStamps(dealId, 0)
        return source.any { runCatching { evidence.isCurrent(it.stamp) }.getOrDefault(false) }
    }

    private suspend fun submit(
        type: ServiceActionType,
        dealId: String,
        transaction: ChainTransaction,
        stateVersion: Int,
        reportKind: Int? = null,
        paidDigest: String? = null,
    ): ServiceActionRecord {
        val requestHash = Blake2b256.digest(RosenStateCodec.encodeTransaction(transaction).encodeToByteArray()).toHex()
        val key = "$type:$dealId:$reportKind:$paidDigest:$stateVersion"
        val id = Blake2b256.digest(key.encodeToByteArray()).toHex()
        store.action(id)?.let {
            require(it.requestHash == requestHash) { "action idempotency conflict" }
            return executor.execute(it)
        }
        val conflicts = store.conflictingActiveInputs(transaction.inputs.map { it.id }.toSet())
        require(conflicts.isEmpty()) { "active action already uses input boxes" }
        val now = clockSeconds()
        val action = ServiceActionRecord(
            id, dealId, type, reportKind, paidDigest, ServiceOutboxState.PREPARED, transaction, requestHash, stateVersion,
            createdAt = now, updatedAt = now,
        )
        store.insertAction(action)
        return executor.execute(action)
    }

    private suspend fun fund(transaction: ChainTransaction): ChainTransaction {
        val funding = funding.fundingBox(minerFeeNanoErg, excludedFundingBoxes())
        return ServiceTransactionSupport.withFunding(transaction, funding, minerFeeNanoErg)
    }

    private suspend fun replaceFunding(transaction: ChainTransaction): ChainTransaction {
        val placeholder = transaction.inputs.first { it.id == FUNDING_PLACEHOLDER }
        val funding = funding.fundingBox(minerFeeNanoErg, excludedFundingBoxes())
        val replaced = transaction.copy(inputs = transaction.inputs.map { if (it.id == placeholder.id) funding else it })
        return ServiceTransactionSupport.withFunding(replaced, funding, minerFeeNanoErg)
    }

    private fun excludedFundingBoxes(): Set<String> = store.actions()
        .filter { it.state !in releasedFundingStates }
        .flatMap { it.transaction.inputs.map { input -> input.id } }
        .toSet()

    private suspend inline fun runStep(block: suspend () -> Unit) {
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
        }
    }

    private fun fundingPlaceholder() = RosenBox(FUNDING_PLACEHOLDER, "", 0, 0, emptyList(), emptyMap())
    private fun terminalDeal(dealId: String) = store.actions(dealId).any {
        it.state == ServiceOutboxState.CONFIRMED && it.type in setOf(ServiceActionType.SERVICE_MERGE, ServiceActionType.NO_DEAL_MERGE, ServiceActionType.USER_PAYOUT)
    }
    private fun terms(record: DealRecord) = RosenDealTerms.decode(record.encodedTerms.hexToBytes(), indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount)
    private fun requiredDeal(dealId: String) = indexer.trackedDeal(dealId)?.box ?: error("untracked deal")
    private fun dispute(dealId: String, kind: Int) = indexer.disputes.values.firstOrNull {
        it.box.byteLists(7)[1].toHex() == dealId && it.box.longs(6)[2] == kind.toLong()
    }?.box

    private fun validPreDeal(stamp: PreDealStamp, keys: List<ByteArray>, poolId: String): Boolean = runCatching {
        stamp.operatorIndex in 0..7 && RosenSchnorr.verify(
            keys[stamp.operatorIndex], RosenProtocol.preDealMessage(poolId.hexToBytes(), stamp.dealId.hexToBytes()), stamp.signature.hexToBytes(),
        )
    }.getOrDefault(false)

    private fun validPayment(stamp: PaymentStamp, keys: List<ByteArray>, poolId: String): Boolean = runCatching {
        stamp.operatorIndex in 0..7 && RosenSchnorr.verify(
            keys[stamp.operatorIndex], RosenProtocol.paymentMessage(
                poolId.hexToBytes(), stamp.dealId.hexToBytes(), stamp.reportKind, stamp.eventDigest.hexToBytes(), stamp.reportHeight.toLong(),
            ), stamp.signature.hexToBytes(),
        )
    }.getOrDefault(false)

    private companion object {
        const val FUNDING_PLACEHOLDER = "service-funding-placeholder"
        val terminalStates = setOf(ServiceOutboxState.CONFIRMED, ServiceOutboxState.REORGED, ServiceOutboxState.CANCELLED)
        val releasedFundingStates = setOf(ServiceOutboxState.REORGED, ServiceOutboxState.CANCELLED)
    }
}
