package p2pgate.rosen.monitor

import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class MonitorProjection(val manifest: DeploymentManifest, private val startHeight: Int) {
    val indexer = RosenIndexer(manifest)
    val deals = mutableMapOf<String, MonitoredDeal>()
    val events = mutableListOf<MonitorDealEvent>()
    val disputes = mutableMapOf<String, MonitoredDispute>()
    val vaults = mutableMapOf<String, MonitoredVault>()
    val pools = mutableMapOf<String, MonitoredPool>()
    private val deploymentId = manifest.deploymentId.toHex()

    fun apply(transaction: ChainTransaction, position: Int) {
        // Events belong to the tracked boxes this transaction spends, not to everything tracked at the time.
        val spentIds = transaction.inputs.mapTo(mutableSetOf()) { it.id }
        val dealsBefore = indexer.deals.filterKeys { it in spentIds }.mapValues { it.value.box }
        val disputesBefore = indexer.disputes.filterKeys { it in spentIds }.mapValues { it.value.box }
        val vaultsBefore = indexer.vaults.filterValues { it.box.id in spentIds }.mapValues { it.value.box }
        val poolsBefore = indexer.pools.filterValues { it.box.id in spentIds }.mapValues { it.value.box }
        val permitPoolId = indexer.pools.entries.firstOrNull { (_, pool) -> pool.permits.values.any { it.id in spentIds } }?.key
        val actionNft = transaction.inputs.firstNotNullOfOrNull { input -> indexer.actions[input.id]?.token(0)?.id }
        transaction.outputs.forEach { output ->
            val token = output.tokens.firstOrNull() ?: return@forEach
            if (token.amount == 1L && manifest.actionScripts[token.id] == output.scriptHash) {
                indexer.registerActionGenesis(output, token.id)
            }
        }
        val recognized = indexer.apply(transaction)
        if (!recognized) {
            val dealId = dealsBefore.values.firstOrNull()?.bytes(4)?.toHex()
            val dispute = disputesBefore.values.firstOrNull()
            val objectId = dealId ?: dispute?.bytes(4)?.toHex() ?: vaultsBefore.keys.firstOrNull()
                ?: poolsBefore.keys.firstOrNull() ?: permitPoolId ?: actionNft ?: return
            event(transaction, position, dealId ?: dispute?.byteLists(7)?.get(1)?.toHex(), objectId, "UNRECOGNIZED_TRACKED_SPEND")
            return
        }

        // A vault that no action box settles may be spent at any input and reads its own variables.
        val vaultInput = transaction.inputs.indexOfFirst { input -> vaultsBefore.values.any { it.id == input.id } }
        val vaultVariables = if (vaultInput < 0) emptyMap() else transaction.variables(vaultInput)
        val vaultAction = vaultVariables[0]?.firstOrNull()?.toInt()?.and(0xff)?.div(10)
        if (actionNft == null && vaultAction == 0) recordCommit(transaction, position, vaultVariables[1])
        synchronizeDeals()
        when (actionNft) {
            manifest.serviceMergeActionNft -> closeDeal(dealsBefore, transaction, position, MonitorDealState.SETTLED, "SERVICE_MERGE")
            manifest.noDealMergeActionNft -> closeDeal(dealsBefore, transaction, position, MonitorDealState.REFUNDED, "NO_DEAL_MERGE")
            manifest.userPayoutActionNft -> closeDeal(dealsBefore, transaction, position, MonitorDealState.PAID_OUT, "USER_PAYOUT")
            manifest.sourceReportActionNft -> {
                val type = if (transaction.variables(2)[1]?.contentEquals(byteArrayOf(1)) == true) "SOURCE_DISPUTE_REPORT" else "SOURCE_REPORT"
                dealsBefore.values.firstOrNull()?.let { event(transaction, position, it.bytes(4).toHex(), it.bytes(4).toHex(), type) }
            }
            manifest.openDisputeActionNft -> dealsBefore.values.firstOrNull()?.let {
                event(transaction, position, it.bytes(4).toHex(), it.bytes(4).toHex(), "OPEN_DISPUTE", mapOf("kind" to (transaction.variables(2)[1]?.firstOrNull()?.toInt().toString())))
            }
            manifest.admitOperatorActionNft -> poolsBefore.keys.firstOrNull()?.let { event(transaction, position, null, it, "ADMIT_OPERATOR") }
            manifest.dissolveActionNft -> poolsBefore.keys.firstOrNull()?.let { event(transaction, position, null, it, "DISSOLVE_POOL") }
        }
        if (actionNft == null && disputesBefore.isNotEmpty()) {
            val dispute = disputesBefore.values.first()
            val dealId = dispute.byteLists(7)[1].toHex()
            val selector = transaction.context[0]?.get(0)?.firstOrNull()?.toInt()?.and(0xff)?.div(10)
            val permitVote = transaction.inputs.any { input -> indexer.pools.values.any { pool -> pool.permits.values.any { it.id == input.id } } } ||
                transaction.outputs.any { output -> output.scriptHash == manifest.permitScriptHash }
            val type = when {
                selector == 4 -> "BURN_DISPUTE"
                permitVote -> "VOTE"
                else -> "FINALIZE_DISPUTE"
            }
            event(transaction, position, dealId, dispute.bytes(4).toHex(), type)
        }
        if (actionNft == null && vaultsBefore.isNotEmpty() && dealsBefore.isEmpty()) {
            val vaultId = vaultsBefore.keys.first()
            when (vaultAction) {
                6 -> event(transaction, position, null, vaultId, "ANNOUNCE_WITHDRAWAL")
                7 -> event(transaction, position, null, vaultId, "COMPLETE_WITHDRAWAL")
            }
        }
        synchronizeDisputes(disputesBefore, transaction.height.toLong())
        synchronizeVaults(vaultsBefore, transaction)
        synchronizePools(poolsBefore, transaction)
    }

    private fun recordCommit(transaction: ChainTransaction, position: Int, termsBytes: ByteArray?) {
        if (termsBytes == null) return
        val terms = runCatching { RosenDealTerms.decode(termsBytes, manifest.disputeMinNanoErg, manifest.minimumPayoutAmount) }.getOrNull() ?: return
        val dealId = terms.dealId.toHex()
        val box = indexer.deals.values.firstOrNull { it.box.bytes(4).contentEquals(terms.dealId) }?.box ?: return
        val vault = indexer.vaults[terms.vaultId.toHex()]?.box ?: return
        deals[dealId] = MonitoredDeal(
            deploymentId = deploymentId,
            dealId = dealId,
            vaultId = terms.vaultId.toHex(),
            serviceId = vault.group(4).toHex(),
            nonce = terms.nonce,
            sourceChain = terms.sourceChain,
            sourceAsset = terms.sourceAsset.toHex(),
            sourceAmount = terms.sourceAmount.toString(),
            destinationChain = terms.destinationChain,
            destinationAsset = terms.destinationAsset.toHex(),
            minimumReceiveAmount = terms.minimumReceiveAmount.toString(),
            collateralAssetId = box.token(1).id,
            payoutAmount = terms.payoutAmount.toString(),
            sourcePoolId = terms.sourcePoolId.toHex(),
            destinationPoolId = terms.destinationPoolId.toHex(),
            attestationPoolId = box.byteLists(6)[3].toHex(),
            signedAt = terms.signedAt,
            commitHeight = transaction.height.toLong(),
            commitTransactionId = transaction.id,
            sourceTimeoutHeight = transaction.height + manifest.timing.sourceTimeout,
            state = MonitorDealState.ACTIVE,
            currentBoxId = box.id,
            serviceDeadline = box.longs(7)[4],
            lastHeight = transaction.height.toLong(),
        )
        event(transaction, position, dealId, dealId, "COMMIT")
    }

    private fun synchronizeDeals() {
        indexer.deals.values.forEach { tracked ->
            val box = tracked.box
            val dealId = box.bytes(4).toHex()
            val current = deals[dealId] ?: return@forEach
            val flags = box.longs(7)[6]
            val kinds = buildSet {
                if (flags % 2 == 1L) add(0)
                if (flags >= 2) add(1)
            }
            deals[dealId] = current.copy(
                state = if (box.longs(7)[3] == 0L) MonitorDealState.ACTIVE else MonitorDealState.USER_PAID,
                currentBoxId = box.id,
                serviceDeadline = box.longs(7)[4],
                disputeKinds = kinds,
                lastHeight = indexer.snapshot().lastHeight.toLong(),
            )
        }
    }

    private fun closeDeal(before: Map<String, RosenBox>, transaction: ChainTransaction, position: Int, state: MonitorDealState, type: String) {
        before.values.firstOrNull()?.let { box ->
            val dealId = box.bytes(4).toHex()
            deals[dealId]?.let { current ->
                deals[dealId] = current.copy(
                    state = state,
                    currentBoxId = null,
                    closedHeight = transaction.height.toLong(),
                    closeTransactionId = transaction.id,
                    lastHeight = transaction.height.toLong(),
                )
            }
            event(transaction, position, dealId, dealId, type)
        }
    }

    private fun synchronizeDisputes(before: Map<String, RosenBox>, height: Long) {
        indexer.disputes.values.forEach { tracked ->
            val box = tracked.box
            val kind = box.longs(6)[2].toInt()
            val originId = box.bytes(4).toHex()
            val id = "$originId:$kind"
            val previous = disputes[id]
            disputes[id] = MonitoredDispute(
                deploymentId = deploymentId,
                disputeId = id,
                dealId = box.byteLists(7)[1].toHex(),
                originId = originId,
                kind = kind,
                openingHeight = box.longs(6)[0],
                votingDeadline = box.longs(6)[1],
                result = box.longs(6)[3],
                paidDigest = box.bytes(9).takeIf { it.isNotEmpty() }?.toHex(),
                votes = box.byteLists(8).mapIndexedNotNull { index, digest -> if (digest.isEmpty()) null else index to digest.toHex() }.toMap(),
                currentBoxId = box.id,
                finalizedHeight = if (box.longs(6)[3] == 0L) previous?.finalizedHeight else box.longs(6)[4],
                consumedHeight = previous?.consumedHeight,
                lastHeight = height,
            )
        }
        before.values.forEach { box ->
            if (indexer.disputes.containsKey(box.id)) return@forEach
            val id = "${box.bytes(4).toHex()}:${box.longs(6)[2]}"
            disputes[id]?.let { current ->
                if (indexer.disputes.values.none { it.box.bytes(4).contentEquals(box.bytes(4)) && it.box.longs(6)[2] == box.longs(6)[2] }) {
                    disputes[id] = current.copy(currentBoxId = null, consumedHeight = height, lastHeight = height)
                }
            }
        }
    }

    private fun synchronizeVaults(before: Map<String, RosenBox>, transaction: ChainTransaction) {
        indexer.vaults.forEach { (vaultId, tracked) ->
            val box = tracked.box
            val previous = vaults[vaultId]
            vaults[vaultId] = MonitoredVault(
                deploymentId = deploymentId,
                vaultId = vaultId,
                serviceId = box.group(4).toHex(),
                collateralAssetId = box.token(1).id,
                collateralAmount = box.token(1).amount.toString(),
                dealTokenId = box.token(2).id,
                dealTokens = box.token(2).amount,
                nanoErg = box.value,
                nonce = box.long(6),
                reservedCollateral = box.longs(8)[0].toString(),
                withdrawalAnnouncedHeight = box.long(7).takeIf { it > 0 },
                withdrawalCompletedHeight = previous?.withdrawalCompletedHeight,
                openDeals = deals.values.count { it.vaultId == vaultId && it.currentBoxId != null },
                creationHeight = previous?.creationHeight ?: box.creationHeight.toLong(),
                lastHeight = transaction.height.toLong(),
                lastTransactionId = transaction.id,
            )
        }
        before.forEach { (vaultId, box) ->
            if (vaultId !in indexer.vaults) {
                vaults[vaultId]?.let { previous ->
                    vaults[vaultId] = previous.copy(
                        collateralAmount = "0", dealTokens = 0, nanoErg = 0, reservedCollateral = "0",
                        openDeals = deals.values.count { it.vaultId == vaultId && it.currentBoxId != null },
                        withdrawalCompletedHeight = transaction.height.toLong(), lastHeight = transaction.height.toLong(), lastTransactionId = transaction.id,
                    )
                } ?: vaults.put(vaultId, withdrawnVault(box, transaction))
            }
        }
    }

    private fun withdrawnVault(box: RosenBox, transaction: ChainTransaction) = MonitoredVault(
        deploymentId, box.token(0).id, box.group(4).toHex(), box.token(1).id, "0", box.token(2).id, 0, 0,
        box.long(6), "0", box.long(7).takeIf { it > 0 }, transaction.height.toLong(), 0,
        box.creationHeight.toLong(), transaction.height.toLong(), transaction.id,
    )

    private fun synchronizePools(before: Map<String, RosenBox>, transaction: ChainTransaction) {
        indexer.pools.forEach { (poolId, tracked) ->
            val box = tracked.box
            val previous = pools[poolId]
            pools[poolId] = MonitoredPool(
                deploymentId, poolId, tracked.formed, box.longs(6)[0], box.token(1).amount, tracked.permits.size,
                false, previous?.creationHeight ?: box.creationHeight.toLong(), transaction.height.toLong(), transaction.id,
            )
        }
        before.forEach { (poolId, box) ->
            if (poolId !in indexer.pools) {
                pools[poolId]?.let { previous ->
                    pools[poolId] = previous.copy(dissolved = poolId in indexer.dissolvedPools, lastHeight = transaction.height.toLong(), lastTransactionId = transaction.id)
                } ?: pools.put(poolId, MonitoredPool(
                    deploymentId, poolId, box.longs(6)[0] == 8L, box.longs(6)[0], 0, 0, poolId in indexer.dissolvedPools,
                    box.creationHeight.toLong(), transaction.height.toLong(), transaction.id,
                ))
            }
        }
    }

    private fun event(
        transaction: ChainTransaction,
        position: Int,
        dealId: String?,
        objectId: String,
        type: String,
        details: Map<String, String> = emptyMap(),
    ) {
        val sequence = events.count { it.height == transaction.height.toLong() && it.transactionPosition == position }
        events += MonitorDealEvent(
            deploymentId, "${deploymentId}:${transaction.height}:$position:$sequence", dealId, objectId, type,
            transaction.height.toLong(), position, transaction.id, details,
        )
    }

    fun emptySnapshot(height: Int = startHeight - 1) = p2pgate.rosen.offchain.RosenIndexerSnapshot(
        emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), height,
    )
}
