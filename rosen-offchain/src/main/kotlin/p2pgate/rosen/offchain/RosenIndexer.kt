package p2pgate.rosen.offchain

import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256

sealed interface RegisterValue
data class BytesValue(val bytes: ByteArray) : RegisterValue
data class LongValue(val value: Long) : RegisterValue
data class LongsValue(val values: List<Long>) : RegisterValue
data class BytesListValue(val values: List<ByteArray>) : RegisterValue
data class TreeValue(val encoded: ByteArray) : RegisterValue
data class GroupValue(val compressed: ByteArray) : RegisterValue

data class RosenToken(val id: String, val amount: Long)
data class RosenBox(
    val id: String,
    val scriptHash: String,
    val value: Long,
    val creationHeight: Int,
    val tokens: List<RosenToken>,
    val registers: Map<Int, RegisterValue>,
    val transactionId: String = id,
    val outputIndex: Int? = null,
) {
    fun bytes(r: Int): ByteArray = (registers[r] as? BytesValue)?.bytes ?: error("R$r is not bytes")
    fun long(r: Int): Long = (registers[r] as? LongValue)?.value ?: error("R$r is not a long")
    fun longs(r: Int): List<Long> = (registers[r] as? LongsValue)?.values ?: error("R$r is not a long list")
    fun byteLists(r: Int): List<ByteArray> = (registers[r] as? BytesListValue)?.values ?: error("R$r is not a byte list")
    fun tree(r: Int): ByteArray = (registers[r] as? TreeValue)?.encoded ?: error("R$r is not a tree")
    fun group(r: Int): ByteArray = (registers[r] as? GroupValue)?.compressed ?: error("R$r is not a group element")
    fun token(index: Int): RosenToken = tokens.getOrElse(index) { error("missing token $index") }
}

data class DeploymentManifest(
    val deploymentId: ByteArray,
    val poolScriptHash: String,
    val vaultScriptHash: String,
    val dealScriptHash: String,
    val disputeScriptHash: String,
    val permitScriptHash: String,
    val actionScripts: Map<String, String>,
    val admitOperatorActionNft: String,
    val sourceReportActionNft: String,
    val openDisputeActionNft: String = "",
    val serviceMergeActionNft: String = "",
    val noDealMergeActionNft: String = "",
    val userPayoutActionNft: String = "",
    val dissolveActionNft: String = "",
    val initialDisputeTokens: Long = 100_000_000,
    val initialOperatorTokens: Long = 8,
    val operatorRsnStake: Long,
    val operatorErgStake: Long,
    val rsnTokenId: String,
    val emptyTree: ByteArray,
    val dealMinNanoErg: Long,
    val disputeMinNanoErg: Long,
    val settlementReserve: Long,
    val vaultMinNanoErg: Long,
    val trackerMinNanoErg: Long,
    val permitMinNanoErg: Long,
    val uiRecipientHash: ByteArray,
    val feeOutputNanoErg: Long = 1_000_000L,
    val uiFeeBps: Long = 5L,
    val minimumPayoutAmount: Long = 10_000L,
    val vaultEmptyTree: ByteArray = SigmaBridge.avlDigest(SigmaBridge.avlEmptyInsertOnly().tree()),
    val timing: RosenTiming = RosenTiming.DEFAULT,
) {
    init {
        deploymentId.requireSize(32, "deploymentId")
        emptyTree.requireSize(33, "emptyTree")
        vaultEmptyTree.requireSize(33, "vaultEmptyTree")
        uiRecipientHash.requireSize(32, "uiRecipientHash")
    }
}

data class ChainTransaction(
    val id: String,
    val height: Int,
    val inputs: List<RosenBox>,
    val dataInputs: List<RosenBox>,
    val outputs: List<RosenBox>,
    val context: Map<Int, Map<Int, ByteArray>> = emptyMap(),
    val signatureLists: Map<Int, Map<Int, List<ByteArray>>> = emptyMap(),
)

data class TrackedPool(var box: RosenBox, val permits: MutableMap<Int, RosenBox> = mutableMapOf()) {
    val formed: Boolean get() = box.longs(6)[0] == 8L
}
data class TrackedVault(var box: RosenBox)
data class TrackedDeal(var box: RosenBox)
data class TrackedDispute(var box: RosenBox)
data class RosenIndexerSnapshot(
    val pools: Map<String, TrackedPool>,
    val vaults: Map<String, TrackedVault>,
    val deals: Map<String, TrackedDeal>,
    val disputes: Map<String, TrackedDispute>,
    val actions: Map<String, RosenBox>,
    val lastHeight: Int,
    val dissolvedPools: Set<String> = emptySet(),
)

class RosenIndexer(val manifest: DeploymentManifest) {
    val pools = mutableMapOf<String, TrackedPool>()
    val vaults = mutableMapOf<String, TrackedVault>()
    val deals = mutableMapOf<String, TrackedDeal>()
    val disputes = mutableMapOf<String, TrackedDispute>()
    val actions = mutableMapOf<String, RosenBox>()
    val dissolvedPools = mutableSetOf<String>()
    private var lastHeight = -1

    @Synchronized
    fun snapshot(): RosenIndexerSnapshot = RosenIndexerSnapshot(
        pools = pools.mapValues { TrackedPool(it.value.box, it.value.permits.toMutableMap()) },
        vaults = vaults.toMap(),
        deals = deals.toMap(),
        disputes = disputes.toMap(),
        actions = actions.toMap(),
        lastHeight = lastHeight,
        dissolvedPools = dissolvedPools.toSet(),
    )

    @Synchronized
    fun restore(snapshot: RosenIndexerSnapshot) {
        pools.clear()
        pools.putAll(snapshot.pools.mapValues { TrackedPool(it.value.box, it.value.permits.toMutableMap()) })
        vaults.clear()
        vaults.putAll(snapshot.vaults)
        deals.clear()
        deals.putAll(snapshot.deals)
        disputes.clear()
        disputes.putAll(snapshot.disputes)
        actions.clear()
        actions.putAll(snapshot.actions)
        dissolvedPools.clear()
        dissolvedPools.addAll(snapshot.dissolvedPools)
        lastHeight = snapshot.lastHeight
    }

    @Synchronized
    fun apply(transaction: ChainTransaction): Boolean {
        require(transaction.height >= lastHeight) { "transactions must be applied in confirmed height order" }
        lastHeight = transaction.height
        val spent = transaction.inputs.flatMap { input -> trackedObjects(input.id) }
        var recognized = false

        if (spent.isEmpty()) {
            transaction.outputs.forEach { output ->
                if (validPoolGenesis(output)) {
                    pools[output.token(0).id] = TrackedPool(output)
                    recognized = true
                }
                if (validVaultGenesis(output)) {
                    vaults[output.token(0).id] = TrackedVault(output)
                    recognized = true
                }
            }
        }

        val actionInput = transaction.inputs.firstOrNull { actions.containsKey(it.id) }
        if (actionInput != null) {
            val action = actions.getValue(actionInput.id)
            recognized = when (action.token(0).id) {
                manifest.admitOperatorActionNft -> applyAdmit(transaction, action)
                manifest.sourceReportActionNft -> applySourceReport(transaction, action)
                manifest.openDisputeActionNft -> applyOpenDispute(transaction, action)
                manifest.serviceMergeActionNft -> applyServiceMerge(transaction, action)
                manifest.noDealMergeActionNft -> applyNoDealMerge(transaction, action)
                manifest.userPayoutActionNft -> applyUserPayout(transaction, action)
                manifest.dissolveActionNft -> applyDissolve(transaction, action)
                else -> false
            }
        } else if (transaction.inputs.any { disputes.containsKey(it.id) }) {
            recognized = applyDisputeTransition(transaction)
        } else if (transaction.inputs.any { input -> vaults.values.any { it.box.id == input.id } }) {
            recognized = when (transaction.context[0]?.get(0)?.firstOrNull()?.toInt()?.and(0xff)?.div(10)) {
                0 -> applyCommit(transaction)
                6 -> applyWithdrawalAnnouncement(transaction)
                7 -> applyWithdrawalCompletion(transaction)
                else -> false
            }
        }

        if (!recognized) spent.forEach { remove(it) }
        return recognized
    }

    fun registerActionGenesis(box: RosenBox, nftId: String) {
        require(manifest.actionScripts[nftId] == box.scriptHash && box.token(0).id == nftId && box.token(0).amount == 1L)
        actions[box.id] = box
    }

    private fun applyAdmit(tx: ChainTransaction, action: RosenBox): Boolean {
        val input = tx.inputs.firstOrNull { input -> pools.values.any { it.box.id == input.id } } ?: return false
        val pool = pools.values.first { it.box.id == input.id }
        if (pool.formed) return false
        val index = tx.context[0]?.get(1)?.firstOrNull()?.toInt()?.and(0xff) ?: return false
        val newKey = tx.context[0]?.get(2) ?: return false
        if (index !in 0..7 || newKey.size != 33 || pool.box.byteLists(4)[index].isNotEmpty()) return false
        if (pool.box.byteLists(4).any { it.contentEquals(newKey) }) return false
        val output = tx.outputs.firstOrNull { it.token(0).id == input.token(0).id } ?: return false
        val permit = tx.outputs.firstOrNull {
            it.scriptHash == manifest.permitScriptHash && it.bytes(5).contentEquals(input.token(0).id.hexToBytes()) && it.long(6) == index.toLong()
        } ?: return false
        val keys = pool.box.byteLists(4).mapIndexed { i, key -> if (i == index) newKey else key }
        val count = pool.box.longs(6)[0] + 1
        val remainingOperatorTokens = input.tokens[2].amount - 1
        val expectedTokens = input.tokens.take(2) +
            if (remainingOperatorTokens > 0) listOf(input.tokens[2].copy(amount = remainingOperatorTokens)) else emptyList()
        val validPool = output.scriptHash == input.scriptHash && output.tokens == expectedTokens &&
            output.byteLists(4) sameBytes keys && output.longs(6) == pool.box.longs(6).toMutableList().also { it[0] = count } &&
            output.tree(5).contentEquals(pool.box.tree(5)) && output.bytes(7).contentEquals(pool.box.bytes(7)) &&
            output.bytes(8).contentEquals(pool.box.bytes(8)) && output.byteLists(9) sameBytes pool.box.byteLists(9)
        val validPermit = permit.tokens == listOf(RosenToken(pool.box.byteLists(9)[0].toHex(), 1), RosenToken(manifest.rsnTokenId, manifest.operatorRsnStake)) &&
            permit.value == manifest.permitMinNanoErg + manifest.operatorErgStake && permit.bytes(4).contentEquals(newKey)
        if (!validPool || !validPermit || !preserveAction(tx, action, 2)) return false
        pool.box = output
        pool.permits[index] = permit
        replaceAction(action, tx)
        return true
    }

    private fun applyWithdrawalAnnouncement(tx: ChainTransaction): Boolean = runCatching {
        val input = tx.inputs.firstOrNull() ?: return false
        val vault = vaults[input.token(0).id]?.takeIf { it.box.id == input.id } ?: return false
        if (input.long(7) != 0L) return false
        val selector = tx.context[0]?.get(0)?.firstOrNull()?.toInt()?.and(0xff) ?: return false
        val output = tx.outputs.getOrNull(selector % 10) ?: return false
        if (output.scriptHash != input.scriptHash || output.value != input.value || output.tokens != input.tokens ||
            output.long(7) < tx.height.toLong() || !registerValuesEqual(output.registers - 7, input.registers - 7)
        ) return false
        vault.box = output
        true
    }.getOrDefault(false)

    private fun applyWithdrawalCompletion(tx: ChainTransaction): Boolean = runCatching {
        val input = tx.inputs.firstOrNull() ?: return false
        val vaultId = input.token(0).id
        val vault = vaults[vaultId]?.takeIf { it.box.id == input.id } ?: return false
        val announcedHeight = input.long(7)
        if (announcedHeight <= 0L || tx.height.toLong() - announcedHeight <= RosenContractTiming.WITHDRAWAL_DELAY) return false
        vaults.remove(vaultId)
        true
    }.getOrDefault(false)

    private fun applyCommit(tx: ChainTransaction): Boolean {
        val input = tx.inputs.firstOrNull { input -> vaults.values.any { it.box.id == input.id } } ?: return false
        val vault = vaults.values.first { it.box.id == input.id }
        val termsBytes = tx.context[0]?.get(1) ?: return false
        val terms = runCatching { RosenDealTerms.decode(termsBytes, manifest.disputeMinNanoErg, manifest.minimumPayoutAmount) }.getOrElse { return false }
        if (!terms.vaultId.contentEquals(input.token(0).id.hexToBytes()) || terms.nonce != input.long(6) + 1) return false
        val source = tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == terms.sourcePoolId.toHex() } ?: return false
        val destination = if (terms.destinationPoolId.contentEquals(terms.sourcePoolId)) source else tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == terms.destinationPoolId.toHex() } ?: return false
        val attestationId = input.bytes(9).toHex()
        val attestation = when (attestationId) {
            source.token(0).id -> source
            destination.token(0).id -> destination
            else -> tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == attestationId } ?: return false
        }
        val serviceSignature = tx.context[0]?.get(2) ?: return false
        if (tx.context[0]?.get(5) == null) return false
        if (!RosenSchnorr.verify(input.group(4), RosenProtocol.serviceMessage(termsBytes), serviceSignature)) return false
        val indices = tx.context[0]?.get(3) ?: return false
        val signatures = tx.signatureLists[0]?.get(4) ?: return false
        if (!validQuorum(indices, signatures, attestation.byteLists(4), RosenProtocol.preDealMessage(attestationId.hexToBytes(), terms.dealId))) return false
        if (input.longs(8)[1] != 0L || terms.payoutAmount >= input.token(1).amount || input.token(2).amount <= 1) return false
        val announcedHeight = input.long(7)
        if (announcedHeight != 0L && tx.height.toLong() > announcedHeight + manifest.timing.withdrawalCommitGrace) return false
        val vaultOut = tx.outputs.firstOrNull { it.token(0).id == input.token(0).id } ?: return false
        val dealOut = tx.outputs.firstOrNull { it.scriptHash == manifest.dealScriptHash && it.bytes(4).contentEquals(terms.dealId) } ?: return false
        val dealErg = manifest.dealMinNanoErg + terms.maxDisputeNanoErg + manifest.settlementReserve
        val expectedRefs = listOf(terms.vaultId, terms.sourcePoolId, terms.destinationPoolId, attestationId.hexToBytes(), manifest.uiRecipientHash)
        val expectedNumbers = listOf(terms.nonce, terms.payoutAmount, dealOut.creationHeight.toLong(), 0, 0, terms.maxDisputeNanoErg, 0)
        val validVault = vaultOut.scriptHash == input.scriptHash && vaultOut.value == input.value - dealErg &&
            vaultOut.token(0) == input.token(0) && vaultOut.token(1).id == input.token(1).id &&
            vaultOut.token(1).amount == input.token(1).amount - terms.payoutAmount && vaultOut.token(2).id == input.token(2).id &&
            vaultOut.token(2).amount == input.token(2).amount - 1 && vaultOut.group(4).contentEquals(input.group(4)) &&
            vaultOut.long(6) == terms.nonce && vaultOut.long(7) == input.long(7) && vaultOut.longs(8) == listOf(input.longs(8)[0] + terms.payoutAmount, 0L) &&
            vaultOut.bytes(9).contentEquals(input.bytes(9)) && !vaultOut.tree(5).contentEquals(input.tree(5))
        val validDeal = dealOut.value == dealErg && dealOut.token(0).id == input.token(2).id && dealOut.token(0).amount == 1L &&
            dealOut.token(1).id == input.token(1).id && dealOut.token(1).amount == terms.payoutAmount &&
            dealOut.bytes(5).contentEquals(terms.backupRecipientHash) && dealOut.byteLists(6) sameBytes expectedRefs &&
            dealOut.longs(7) == expectedNumbers && dealOut.bytes(8).isEmpty()
        if (!validVault || !validDeal) return false
        vault.box = vaultOut
        deals[dealOut.id] = TrackedDeal(dealOut)
        return true
    }

    private fun applySourceReport(tx: ChainTransaction, action: RosenBox): Boolean {
        val input = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        val output = tx.outputs.firstOrNull { it.bytes(4).contentEquals(input.bytes(4)) && it.scriptHash == manifest.dealScriptHash } ?: return false
        if (tx.context[0]?.get(1)?.contentEquals(byteArrayOf(1)) == true) return applySourceDisputeReport(tx, action)
        if (tx.context[0]?.get(1)?.contentEquals(byteArrayOf(0)) != true || input.longs(7)[3] != 0L) return false
        val digest = tx.context[0]?.get(2) ?: return false
        val height = tx.context[0]?.get(3).toLongValue() ?: return false
        val indices = tx.context[0]?.get(4) ?: return false
        val signatures = tx.signatureLists[0]?.get(5) ?: return false
        val poolId = input.byteLists(6)[1].toHex()
        val tracker = tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == poolId } ?: return false
        if (!ReportHeightPolicy.acceptableForContract(height, output.creationHeight.toLong(), input.longs(7)[2], RosenContractTiming.REPORT_MAX_AGE) ||
            !validQuorum(indices, signatures, tracker.byteLists(4), RosenProtocol.paymentMessage(poolId.hexToBytes(), input.bytes(4), 0, digest, height)) ||
            !preserveAction(tx, action, 1)
        ) return false
        val expected = input.longs(7).toMutableList().also { it[3] = 1; it[4] = height + RosenContractTiming.SERVICE_TIMEOUT }
        if (output.value != input.value || output.tokens != input.tokens || !output.bytes(5).contentEquals(input.bytes(5)) ||
            !(output.byteLists(6) sameBytes input.byteLists(6)) || output.longs(7) != expected || !output.bytes(8).contentEquals(input.bytes(8))
        ) return false
        deals.remove(input.id)
        deals[output.id] = TrackedDeal(output)
        replaceAction(action, tx)
        return true
    }

    private fun applySourceDisputeReport(tx: ChainTransaction, action: RosenBox): Boolean {
        val deal = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        val pool = tx.inputs.getOrNull(3)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } } ?: return false
        val dispute = tx.inputs.getOrNull(4)?.let { disputes[it.id]?.box } ?: return false
        if (deal.longs(7)[3] != 0L || dispute.longs(6)[2] != 0L || dispute.longs(6)[3] != 1L) return false
        val origin = deal.originId()
        val dealKey = deal.byteLists(6)[0] + java.nio.ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
        if (!dispute.bytes(4).contentEquals(origin) || !dispute.bytes(5).contentEquals(dealKey) ||
            !dispute.byteLists(7)[0].contentEquals(pool.box.token(0).id.hexToBytes()) || !dispute.byteLists(7)[1].contentEquals(deal.bytes(4)) ||
            dispute.bytes(9).size != 32
        ) return false
        val output = tx.outputs.firstOrNull { it.scriptHash == manifest.dealScriptHash && it.bytes(4).contentEquals(deal.bytes(4)) } ?: return false
        val trackerOut = tx.outputs.firstOrNull { it.token(0).id == pool.box.token(0).id } ?: return false
        val height = dispute.longs(6)[4]
        val expected = deal.longs(7).toMutableList().also { it[3] = 1; it[4] = height + RosenContractTiming.SERVICE_TIMEOUT }
        val expectedTokens = listOf(pool.box.tokens[0], pool.box.tokens[1].copy(amount = pool.box.tokens[1].amount + 1)) + pool.box.tokens.drop(2)
        if (output.value != deal.value || output.tokens != deal.tokens || !output.bytes(5).contentEquals(deal.bytes(5)) ||
            !(output.byteLists(6) sameBytes deal.byteLists(6)) || output.longs(7) != expected ||
            trackerOut.value != pool.box.value + dispute.value || trackerOut.tokens != expectedTokens ||
            !registerValuesEqual(trackerOut.registers, pool.box.registers) || !preserveAction(tx, action, 1)
        ) return false
        pool.box = trackerOut
        deals.remove(deal.id)
        deals[output.id] = TrackedDeal(output)
        disputes.remove(dispute.id)
        replaceAction(action, tx)
        return true
    }

    private fun applyServiceMerge(tx: ChainTransaction, action: RosenBox): Boolean {
        val vault: TrackedVault = tx.inputs.firstOrNull { input -> vaults.values.any { it.box.id == input.id } }?.let { input -> vaults.values.first { it.box.id == input.id } } ?: return false
        val deal: RosenBox = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        if (deal.longs(7)[3] != 1L || vault.box.longs(8)[0] < deal.longs(7)[1]) return false
        val form = tx.context[0]?.get(1)?.firstOrNull()?.toInt() ?: return false
        val digest = tx.context[0]?.get(2) ?: return false
        val height = tx.context[0]?.get(3).toLongValue() ?: return false
        val source: TrackedPool = tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == deal.byteLists(6)[1].toHex() }?.let { pools[it.token(0).id] } ?: return false
        val destination: TrackedPool = (if (form == 1) {
            tx.inputs.getOrNull(3)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } }
        } else if (deal.byteLists(6)[2].contentEquals(deal.byteLists(6)[1])) source else {
            tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == deal.byteLists(6)[2].toHex() }?.let { pools[it.token(0).id] }
        }) ?: return false
        val attestationId = deal.byteLists(6)[3].toHex()
        val attestation: TrackedPool = when (attestationId) {
            source.box.token(0).id -> source
            destination.box.token(0).id -> destination
            else -> tx.dataInputs.firstOrNull { pools[it.token(0).id]?.formed == true && it.token(0).id == attestationId }?.let { pools[it.token(0).id] } ?: return false
        }
        if (form == 0) {
            val indices = tx.context[0]?.get(4) ?: return false
            val signatures = tx.signatureLists[0]?.get(5) ?: return false
            if (!ReportHeightPolicy.acceptableForContract(height, tx.height.toLong(), deal.longs(7)[2]) ||
                !validQuorum(indices, signatures, destination.box.byteLists(4), RosenProtocol.paymentMessage(destination.box.token(0).id.hexToBytes(), deal.bytes(4), 1, digest, height))
            ) return false
        } else if (form == 1) {
            val dispute = tx.inputs.getOrNull(4)?.let { disputes[it.id]?.box } ?: return false
            if (dispute.longs(6)[2] != 1L || dispute.longs(6)[3] != 1L || dispute.longs(6)[4] != height || !dispute.bytes(9).contentEquals(digest)) return false
        } else return false
        val payout = deal.longs(7)[1]
        val poolFee = payout * 5 / 10000
        val uiFee = payout * manifest.uiFeeBps / 10000
        val totalFee = 3 * poolFee + uiFee
        val vaultOutIndex = tx.context[0]?.get(6)?.firstOrNull()?.toInt() ?: return false
        val vaultOut = tx.outputs.getOrNull(vaultOutIndex) ?: return false
        val feeIndexes = (7..10).map { tx.context[0]?.get(it)?.firstOrNull()?.toInt() ?: return false }
        val fees = feeIndexes.map { tx.outputs.getOrNull(it) ?: return false }
        val recipients = listOf(source.box.bytes(7), destination.box.bytes(7), attestation.box.bytes(7), deal.byteLists(6)[4])
        val amounts = listOf(poolFee, poolFee, poolFee, uiFee)
        if (fees.indices.any { i ->
                fees[i].value != manifest.feeOutputNanoErg || fees[i].scriptHash != recipients[i].toHex() || fees[i].tokens != listOf(RosenToken(deal.token(1).id, amounts[i]))
            }
        ) return false
        val expectedNumbers = vault.box.longs(8).toMutableList().also { it[0] -= payout }
        if (vaultOut.scriptHash != vault.box.scriptHash || vaultOut.value != vault.box.value + deal.value - 4 * manifest.feeOutputNanoErg ||
            vaultOut.token(0) != vault.box.token(0) || vaultOut.token(1).id != vault.box.token(1).id ||
            vaultOut.token(1).amount != vault.box.token(1).amount + payout - totalFee || vaultOut.token(2).id != vault.box.token(2).id ||
            vaultOut.longs(8) != expectedNumbers || !registerValuesEqual(vaultOut.registers - 8, vault.box.registers - 8) || !preserveAction(tx, action, 5)
        ) return false
        if (form == 1) {
            val dispute = tx.inputs[4]
            val trackerOut = tx.outputs.firstOrNull { it.token(0).id == destination.box.token(0).id } ?: return false
            val expectedTokens = listOf(destination.box.tokens[0], destination.box.tokens[1].copy(amount = destination.box.tokens[1].amount + 1)) + destination.box.tokens.drop(2)
            if (trackerOut.value != destination.box.value + dispute.value || trackerOut.tokens != expectedTokens || !registerValuesEqual(trackerOut.registers, destination.box.registers)) return false
            destination.box = trackerOut
            disputes.remove(dispute.id)
        }
        vault.box = vaultOut
        deals.remove(deal.id)
        replaceAction(action, tx)
        return true
    }

    private fun applyNoDealMerge(tx: ChainTransaction, action: RosenBox): Boolean {
        val vault = tx.inputs.firstOrNull { input -> vaults.values.any { it.box.id == input.id } }
            ?.let { input -> vaults.values.first { it.box.id == input.id } } ?: return false
        val deal = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        val numbers = deal.longs(7)
        val payout = numbers[1]
        if (numbers[3] != 0L || tx.height.toLong() <= numbers[2] + RosenContractTiming.SOURCE_TIMEOUT || vault.box.longs(8)[0] < payout) return false
        val sourceForm = numbers[6] % 2 == 1L
        val source = if (sourceForm) {
            tx.inputs.getOrNull(3)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } }
        } else null
        val dispute = if (sourceForm) tx.inputs.getOrNull(4)?.let { disputes[it.id]?.box } else null
        if (sourceForm && (source == null || dispute == null)) return false
        if (source != null && source.box.token(0).id != deal.byteLists(6)[1].toHex()) return false

        val vaultOutIndex = tx.context[0]?.get(1)?.firstOrNull()?.toInt()?.and(0xff) ?: return false
        val vaultOut = tx.outputs.getOrNull(vaultOutIndex) ?: return false
        val expectedTokens = listOf(
            vault.box.tokens[0], vault.box.tokens[1].copy(amount = vault.box.tokens[1].amount + payout),
            vault.box.tokens[2].copy(amount = vault.box.tokens[2].amount + 1),
        )
        val expectedNumbers = vault.box.longs(8).toMutableList().also { it[0] -= payout }
        if (vaultOut.scriptHash != vault.box.scriptHash || vaultOut.value != vault.box.value + deal.value ||
            vaultOut.tokens != expectedTokens || vaultOut.longs(8) != expectedNumbers ||
            !registerValuesEqual(vaultOut.registers - 8, vault.box.registers - 8) || !preserveAction(tx, action, 1)
        ) return false

        val trackerOut = if (source != null && dispute != null) {
            validConsumedDispute(tx, deal, source.box, dispute, expectedKind = 0, expectedResult = 2) ?: return false
        } else null
        if (source != null && trackerOut != null) source.box = trackerOut
        if (dispute != null) disputes.remove(dispute.id)
        vault.box = vaultOut
        deals.remove(deal.id)
        replaceAction(action, tx)
        return true
    }

    private fun applyUserPayout(tx: ChainTransaction, action: RosenBox): Boolean {
        val vault = tx.inputs.firstOrNull { input -> vaults.values.any { it.box.id == input.id } }
            ?.let { input -> vaults.values.first { it.box.id == input.id } } ?: return false
        val deal = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        val numbers = deal.longs(7)
        val payout = numbers[1]
        if (numbers[3] != 1L || tx.height <= numbers[4] || vault.box.longs(8)[0] < payout) return false
        val source = tx.dataInputs.firstOrNull {
            pools[it.token(0).id]?.formed == true && it.token(0).id == deal.byteLists(6)[1].toHex()
        }?.let { pools[it.token(0).id] } ?: return false
        val disputeForm = numbers[6] >= 2
        val destination = (if (disputeForm) {
            tx.inputs.getOrNull(3)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } }
        } else if (deal.byteLists(6)[2].contentEquals(deal.byteLists(6)[1])) source else {
            tx.dataInputs.firstOrNull {
                pools[it.token(0).id]?.formed == true && it.token(0).id == deal.byteLists(6)[2].toHex()
            }?.let { pools[it.token(0).id] }
        }) ?: return false
        if (!destination.formed) return false
        val attestationId = deal.byteLists(6)[3].toHex()
        val attestation = when (attestationId) {
            source.box.token(0).id -> source
            destination.box.token(0).id -> destination
            else -> tx.dataInputs.firstOrNull {
                pools[it.token(0).id]?.formed == true && it.token(0).id == attestationId
            }?.let { pools[it.token(0).id] } ?: return false
        }
        val dispute = if (disputeForm) tx.inputs.getOrNull(4)?.let { disputes[it.id]?.box } else null
        if (disputeForm && dispute == null) return false

        val poolFee = payout * 20 / 10000
        val attestationFee = payout * 5 / 10000
        val uiFee = payout * (2 * manifest.uiFeeBps) / 10000
        val amounts = listOf(poolFee, poolFee, attestationFee, uiFee, payout - 2 * poolFee - attestationFee - uiFee)
        val recipients = listOf(source.box.bytes(7), destination.box.bytes(7), attestation.box.bytes(7), deal.byteLists(6)[4], deal.bytes(5))
        val feeIndexes = (2..6).map { tx.context[0]?.get(it)?.firstOrNull()?.toInt()?.and(0xff) ?: return false }
        val fees = feeIndexes.map { tx.outputs.getOrNull(it) ?: return false }
        if (fees.indices.any { index ->
                fees[index].value != manifest.feeOutputNanoErg || fees[index].scriptHash != recipients[index].toHex() ||
                    fees[index].tokens != listOf(RosenToken(deal.token(1).id, amounts[index]))
            }
        ) return false
        val vaultOutIndex = tx.context[0]?.get(1)?.firstOrNull()?.toInt()?.and(0xff) ?: return false
        val vaultOut = tx.outputs.getOrNull(vaultOutIndex) ?: return false
        val expectedTokens = listOf(
            vault.box.tokens[0], vault.box.tokens[1], vault.box.tokens[2].copy(amount = vault.box.tokens[2].amount + 1),
        )
        val expectedNumbers = vault.box.longs(8).toMutableList().also { it[0] -= payout }
        if (vaultOut.scriptHash != vault.box.scriptHash || vaultOut.value != vault.box.value + deal.value - 5 * manifest.feeOutputNanoErg ||
            vaultOut.tokens != expectedTokens || vaultOut.longs(8) != expectedNumbers ||
            !registerValuesEqual(vaultOut.registers - 8, vault.box.registers - 8) || !preserveAction(tx, action, 6)
        ) return false

        val trackerOut = if (dispute != null) {
            validConsumedDispute(tx, deal, destination.box, dispute, expectedKind = 1, expectedResult = 2) ?: return false
        } else null
        if (trackerOut != null) destination.box = trackerOut
        if (dispute != null) disputes.remove(dispute.id)
        vault.box = vaultOut
        deals.remove(deal.id)
        replaceAction(action, tx)
        return true
    }

    private fun validConsumedDispute(
        tx: ChainTransaction,
        deal: RosenBox,
        pool: RosenBox,
        dispute: RosenBox,
        expectedKind: Long,
        expectedResult: Long,
    ): RosenBox? {
        if (tx.context[4]?.get(0)?.firstOrNull()?.toInt()?.and(0xff)?.div(10) != 3) return null
        val numbers = dispute.longs(6)
        val dealKey = deal.byteLists(6)[0] + java.nio.ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()
        if (numbers[2] != expectedKind || numbers[3] != expectedResult ||
            !dispute.bytes(4).contentEquals(deal.originId()) || !dispute.bytes(5).contentEquals(dealKey) ||
            !(dispute.byteLists(7) sameBytes listOf(pool.token(0).id.hexToBytes(), deal.bytes(4))) ||
            dispute.token(0).id != pool.token(1).id || dispute.token(0).amount != 1L
        ) return null
        val outputIndex = tx.context[4]?.get(1)?.firstOrNull()?.toInt()?.and(0xff) ?: return null
        val output = tx.outputs.getOrNull(outputIndex) ?: return null
        val expectedTokens = listOf(pool.tokens[0], pool.tokens[1].copy(amount = pool.tokens[1].amount + 1)) + pool.tokens.drop(2)
        if (output.scriptHash != pool.scriptHash || output.value != pool.value + dispute.value ||
            output.tokens != expectedTokens || !registerValuesEqual(output.registers, pool.registers)
        ) return null
        return output
    }

    private fun applyOpenDispute(tx: ChainTransaction, action: RosenBox): Boolean {
        val deal = tx.inputs.firstOrNull { deals.containsKey(it.id) } ?: return false
        val tracker = tx.inputs.getOrNull(3)?.let { candidate -> pools.values.firstOrNull { it.box.id == candidate.id } } ?: return false
        val kind = tx.context[0]?.get(1)?.firstOrNull()?.toInt() ?: return false
        if (kind != 0 && kind != 1) return false
        val numbers = deal.longs(7)
        val height = tx.height
        if (kind == 0 && (numbers[3] != 0L || numbers[6] % 2 != 0L || height < numbers[2] + RosenContractTiming.SOURCE_DISPUTE_OPEN_DELAY || height > numbers[2] + RosenContractTiming.SOURCE_TIMEOUT)) return false
        if (kind == 1 && (numbers[3] != 1L || numbers[6] >= 2L || height > numbers[4])) return false
        val selectedPool = deal.byteLists(6)[if (kind == 0) 1 else 2].toHex()
        if (tracker.box.token(0).id != selectedPool || !tracker.formed) return false
        val vault = tx.dataInputs.firstOrNull { vaults.values.any { v -> v.box.id == it.id } } ?: return false
        if (vault.token(0).id != deal.byteLists(6)[0].toHex() || vault.token(2).id != deal.token(0).id) return false
        val origin = deal.originId()
        val flag = if (kind == 0) 1L else 2L
        val dealOut = tx.outputs.firstOrNull { it.scriptHash == manifest.dealScriptHash && it.bytes(4).contentEquals(deal.bytes(4)) } ?: return false
        val trackerOut = tx.outputs.firstOrNull { it.token(0).id == tracker.box.token(0).id } ?: return false
        val dispute = tx.outputs.firstOrNull { it.scriptHash == manifest.disputeScriptHash && it.bytes(4).contentEquals(origin) } ?: return false
        val expectedNumbers = numbers.toMutableList().also { it[6] += flag }
        val dealKey = deal.byteLists(6)[0] + java.nio.ByteBuffer.allocate(8).putLong(numbers[0]).array()
        val validDeal = dealOut.value == deal.value - manifest.disputeMinNanoErg && dealOut.tokens == deal.tokens &&
            dealOut.longs(7) == expectedNumbers && dealOut.bytes(8).contentEquals(origin) && dealOut.bytes(5).contentEquals(deal.bytes(5)) &&
            dealOut.byteLists(6) sameBytes deal.byteLists(6)
        val validDispute = dispute.value == manifest.disputeMinNanoErg && dispute.token(0).id == tracker.box.token(1).id && dispute.token(0).amount == 1L &&
            dispute.bytes(5).contentEquals(dealKey) && dispute.longs(6) == listOf(height.toLong(), height + RosenContractTiming.VOTING_PERIOD, kind.toLong(), 0, 0) &&
            dispute.byteLists(7) sameBytes listOf(selectedPool.hexToBytes(), deal.bytes(4)) &&
            dispute.byteLists(8).let { it.size == 8 && it.all(ByteArray::isEmpty) } && dispute.bytes(9).isEmpty()
        val expectedTrackerTokens = listOf(tracker.box.tokens[0], tracker.box.tokens[1].copy(amount = tracker.box.tokens[1].amount - 1)) + tracker.box.tokens.drop(2)
        val validTracker = trackerOut.value == tracker.box.value && trackerOut.tokens == expectedTrackerTokens &&
            registerValuesEqual(trackerOut.registers - 5, tracker.box.registers - 5) &&
            (tx.context[0]?.get(4)?.firstOrNull()?.toInt() == 1 || !trackerOut.tree(5).contentEquals(tracker.box.tree(5)))
        if (!validDeal || !validDispute || !validTracker || !preserveAction(tx, action, 3)) return false
        tracker.box = trackerOut
        deals.remove(deal.id)
        deals[dealOut.id] = TrackedDeal(dealOut)
        disputes[dispute.id] = TrackedDispute(dispute)
        replaceAction(action, tx)
        return true
    }

    private fun applyDisputeTransition(tx: ChainTransaction): Boolean {
        val dispute = tx.inputs.firstOrNull { disputes.containsKey(it.id) } ?: return false
        if (tx.context[0]?.get(0)?.firstOrNull()?.toInt()?.and(0xff)?.div(10) == 4) return applyBurn(tx, dispute)
        val permit = tx.inputs.firstOrNull { input -> pools.values.any { pool -> pool.permits.values.any { it.id == input.id } } }
        return if (permit != null) applyVote(tx, dispute, permit) else applyFinalizeDispute(tx, dispute)
    }

    private fun applyBurn(tx: ChainTransaction, dispute: RosenBox): Boolean {
        if (tx.height.toLong() <= dispute.longs(6)[0] + RosenContractTiming.DISPUTE_BURN_DELAY || tx.outputs.any { it.tokens.isNotEmpty() }) return false
        disputes.remove(dispute.id)
        return true
    }

    private fun applyVote(tx: ChainTransaction, dispute: RosenBox, permit: RosenBox): Boolean {
        val poolId = dispute.byteLists(7)[0].toHex()
        val pool = pools[poolId] ?: return false
        val index = permit.long(6).toInt()
        if (pool.permits[index]?.id != permit.id || !pool.formed) return false
        if (dispute.longs(6)[3] != 0L || tx.height > dispute.longs(6)[1]) return false
        val digest = tx.context[0]?.get(2) ?: return false
        if (digest.size != 32 || dispute.byteLists(8)[index].isNotEmpty()) return false
        val disputeOut = tx.outputs.firstOrNull { it.scriptHash == manifest.disputeScriptHash && it.bytes(4).contentEquals(dispute.bytes(4)) } ?: return false
        val permitOut = tx.outputs.firstOrNull { it.scriptHash == manifest.permitScriptHash && it.long(6) == index.toLong() } ?: return false
        if (permitOut.value != permit.value || permitOut.tokens != permit.tokens || !registerValuesEqual(permitOut.registers, permit.registers)) return false
        val votes = dispute.byteLists(8).mapIndexed { i, old -> if (i == index) digest else old }
        if (disputeOut.value != dispute.value || disputeOut.tokens != dispute.tokens || !(disputeOut.byteLists(8) sameBytes votes) ||
            !registerValuesEqual(disputeOut.registers - 8, dispute.registers - 8)
        ) return false
        pool.permits[index] = permitOut
        disputes.remove(dispute.id)
        disputes[disputeOut.id] = TrackedDispute(disputeOut)
        return true
    }

    private fun applyFinalizeDispute(tx: ChainTransaction, dispute: RosenBox): Boolean {
        if (dispute.longs(6)[3] != 0L) return false
        val digest = tx.context[0]?.get(1) ?: ByteArray(0)
        val votes = dispute.byteLists(8).filter { it.contentEquals(digest) }.size
        val paid = digest.size == 32 && votes >= 5
        if (!paid && (tx.height <= dispute.longs(6)[1] || dispute.byteLists(8).any { candidate -> candidate.isNotEmpty() && dispute.byteLists(8).count { it.contentEquals(candidate) } >= 5 })) return false
        val output = tx.outputs.firstOrNull { it.scriptHash == manifest.disputeScriptHash && it.bytes(4).contentEquals(dispute.bytes(4)) } ?: return false
        val result = if (paid) 1L else 2L
        val expected = dispute.longs(6).toMutableList().also { it[3] = result; it[4] = tx.height.toLong() }
        if (output.value != dispute.value || output.tokens != dispute.tokens || output.longs(6) != expected ||
            output.bytes(9).size != (if (paid) 32 else 0) || (paid && !output.bytes(9).contentEquals(digest)) ||
            !registerValuesEqual(output.registers - 6 - 9, dispute.registers - 6 - 9)
        ) return false
        disputes.remove(dispute.id)
        disputes[output.id] = TrackedDispute(output)
        return true
    }

    private fun validPoolGenesis(box: RosenBox): Boolean = runCatching {
        box.scriptHash == manifest.poolScriptHash && box.value >= manifest.trackerMinNanoErg && box.tokens == listOf(
            RosenToken(box.token(0).id, 1), RosenToken(box.token(1).id, manifest.initialDisputeTokens), RosenToken(box.token(2).id, manifest.initialOperatorTokens),
        ) && box.byteLists(4).let { it.size == 8 && it.all(ByteArray::isEmpty) } && box.tree(5).contentEquals(manifest.emptyTree) &&
            box.longs(6) == listOf(0, 5, RosenContractTiming.VOTING_PERIOD, manifest.operatorRsnStake, manifest.operatorErgStake) &&
            box.bytes(8).toHex() == manifest.rsnTokenId && box.byteLists(9) sameBytes listOf(box.token(2).id.hexToBytes(), box.token(1).id.hexToBytes())
    }.getOrDefault(false)

    private fun validVaultGenesis(box: RosenBox): Boolean {
        if (box.scriptHash != manifest.vaultScriptHash || box.value < manifest.vaultMinNanoErg) return false
        if (box.token(0).amount != 1L || box.token(1).amount <= 0 || box.token(2).amount <= 1) return false
        if (!box.tree(5).contentEquals(manifest.vaultEmptyTree) || box.long(6) != -1L || box.longs(8) != listOf(0L, 0L)) return false
        return pools[box.bytes(9).toHex()]?.formed == true
    }

    private fun applyDissolve(tx: ChainTransaction, action: RosenBox): Boolean = runCatching {
        if (tx.inputs.size != 11 || tx.outputs.size < 9) return false
        if (action.tokens != listOf(RosenToken(manifest.dissolveActionNft, 1L))) return false
        if (tx.inputs[2].id != action.id) return false
        if (tx.inputs[1].scriptHash == manifest.permitScriptHash) return false

        val trackerInput = tx.inputs[0]
        val poolNftId = trackerInput.tokens.firstOrNull()?.id ?: return false
        val pool = pools[poolNftId] ?: return false
        val tracker = pool.box
        if (trackerInput.id != tracker.id || tracker.scriptHash != manifest.poolScriptHash) return false
        val poolNftBytes = poolNftId.hexToBytes().takeIf { it.size == 32 } ?: return false
        val trackerIdBytes = tracker.id.hexToBytes().takeIf { it.size == 32 } ?: return false

        val keys = tracker.byteLists(4)
        val params = tracker.longs(6)
        val tokenIds = tracker.byteLists(9)
        if (keys.size != 8 || keys.any { it.size != 33 }) return false
        if (params.size != 5 || params[0] != 8L || params[1] != 5L || params[2] != 180L || params[3] <= 0L) return false
        if (tokenIds.size != 2) return false
        val operatorTokenId = tokenIds[0].toHex()
        val disputeTokenId = tokenIds[1].toHex()
        val rsnTokenId = tracker.bytes(8).toHex()
        if (tracker.bytes(8).size != 32 || tracker.bytes(7).size != 32) return false
        if (tokenIds[0].size != 32 || tokenIds[1].size != 32) return false
        if (poolNftId == operatorTokenId || poolNftId == disputeTokenId || operatorTokenId == disputeTokenId) return false
        if (tracker.tokens.size != 2 || tracker.tokens[0] != RosenToken(poolNftId, 1L) || tracker.tokens[1].id != disputeTokenId) {
            return false
        }
        val operatorRsnStake = params[3]

        (0..7).forEach { index ->
            val permit = tx.inputs[3 + index]
            if (pool.permits[index]?.id != permit.id) return false
            if (permit.scriptHash != manifest.permitScriptHash) return false
            if (permit.tokens != listOf(
                    RosenToken(operatorTokenId, 1L),
                    RosenToken(rsnTokenId, operatorRsnStake),
                )
            ) return false
            if (permit.bytes(5).size != 32 || !permit.bytes(5).contentEquals(poolNftBytes)) return false
            if (permit.long(6) != index.toLong()) return false
            if (permit.bytes(4).size != 33 || !permit.bytes(4).contentEquals(keys[index])) return false

            val refund = tx.outputs.getOrNull(index) ?: return false
            val refundScriptHash = SigmaBridge.p2pkScriptHash(keys[index]).toHex()
            if (refund.scriptHash != refundScriptHash) return false
            if (refund.value != permit.value) return false
            if (refund.tokens != listOf(RosenToken(rsnTokenId, operatorRsnStake))) return false
        }

        val indices = tx.context[0]?.get(1) ?: return false
        val signatures = tx.signatureLists[0]?.get(2) ?: return false
        val message = RosenProtocol.dissolveMessage(poolNftBytes, trackerIdBytes)
        if (!validQuorum(indices, signatures, keys, message)) return false

        val burnedIds = setOf(poolNftId, operatorTokenId, disputeTokenId)
        if (tx.outputs.any { output -> output.tokens.any { it.id in burnedIds } }) return false

        val residual = tx.outputs[8]
        if (residual.scriptHash != tracker.bytes(7).toHex() || residual.value != tracker.value || residual.tokens.isNotEmpty()) return false

        // All checks passed; apply the terminal pool dissolution and retire the action.
        pools.remove(poolNftId)
        pool.permits.clear()
        dissolvedPools += poolNftId
        actions.remove(action.id)
        true
    }.getOrDefault(false)

    private fun validQuorum(indices: ByteArray, signatures: List<ByteArray>, keys: List<ByteArray>, message: ByteArray): Boolean {
        if (indices.size != 5 || signatures.size != 5 || (0 until 4).any { indices[it] >= indices[it + 1] }) return false
        return indices.indices.all { i ->
            val index = indices[i].toInt()
            index in keys.indices && RosenSchnorr.verify(keys[index], message, signatures[i])
        }
    }

    private fun preserveAction(tx: ChainTransaction, action: RosenBox, outputIndex: Int): Boolean = tx.outputs.getOrNull(outputIndex)?.let {
        it.scriptHash == action.scriptHash && it.value >= action.value && it.tokens == action.tokens
    } == true

    private fun replaceAction(action: RosenBox, tx: ChainTransaction) {
        actions.remove(action.id)
        tx.outputs.first { it.scriptHash == action.scriptHash && it.tokens == action.tokens }.let { actions[it.id] = it }
    }

    private fun trackedObjects(id: String): List<Any> = listOfNotNull(
        pools.values.firstOrNull { it.box.id == id }, vaults.values.firstOrNull { it.box.id == id },
        deals[id], disputes[id], actions[id], pools.values.flatMap { it.permits.values }.firstOrNull { it.id == id },
    )

    private fun remove(obj: Any) {
        when (obj) {
            is TrackedPool -> { pools.remove(obj.box.token(0).id); obj.permits.clear() }
            is TrackedVault -> vaults.remove(obj.box.token(0).id)
            is TrackedDeal -> deals.remove(obj.box.id)
            is TrackedDispute -> disputes.remove(obj.box.id)
            is RosenBox -> {
                actions.remove(obj.id)
                pools.values.forEach { it.permits.entries.removeIf { entry -> entry.value.id == obj.id } }
            }
        }
    }
}

private fun ByteArray?.toLongValue(): Long? = this?.let { java.nio.ByteBuffer.wrap(it).long }

private infix fun List<ByteArray>.sameBytes(other: List<ByteArray>): Boolean =
    size == other.size && indices.all { this[it].contentEquals(other[it]) }

private fun registerValuesEqual(left: Map<Int, RegisterValue>, right: Map<Int, RegisterValue>): Boolean {
    if (left.keys != right.keys) return false
    return left.keys.all { key ->
        val a = left[key]
        val b = right[key]
        when {
            a is BytesValue && b is BytesValue -> a.bytes.contentEquals(b.bytes)
            a is LongValue && b is LongValue -> a.value == b.value
            a is LongsValue && b is LongsValue -> a.values == b.values
            a is BytesListValue && b is BytesListValue -> a.values sameBytes b.values
            a is TreeValue && b is TreeValue -> a.encoded.contentEquals(b.encoded)
            a is GroupValue && b is GroupValue -> a.compressed.contentEquals(b.compressed)
            else -> false
        }
    }
}

fun RosenBox.originId(): ByteArray = if (bytes(8).isNotEmpty()) {
    bytes(8)
} else if (id.length == 64 && runCatching { id.hexToBytes() }.isSuccess) {
    id.hexToBytes()
} else {
    Blake2b256.digest(id.encodeToByteArray())
}
