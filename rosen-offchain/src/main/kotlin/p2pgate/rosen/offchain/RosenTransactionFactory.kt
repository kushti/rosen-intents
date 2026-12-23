package p2pgate.rosen.offchain

import java.nio.ByteBuffer
import p2pgate.contracts.SigmaBridge
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.nostr.QuorumStamp

object RosenTransactionFactory {
    fun announceWithdrawal(
        indexer: RosenIndexer,
        vaultId: String,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "vault-service",
    ): ChainTransaction {
        val vault = indexer.vaults[vaultId]?.box ?: error("untracked vault")
        require(vault.long(7) == 0L) { "withdrawal is already announced" }
        val vaultOut = vault.copy(
            id = "$transactionId:0", creationHeight = height,
            registers = vault.registers + (7 to LongValue(height.toLong())),
        )
        val transaction = ChainTransaction(
            transactionId, height, listOf(vault), emptyList(), listOf(vaultOut),
            context = mapOf(0 to mapOf(0 to byteArrayOf(60))),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, vaultId.hexToBytes())
        return transaction
    }

    fun completeWithdrawal(
        indexer: RosenIndexer,
        vaultId: String,
        outputs: List<RosenBox>,
        transactionId: String,
        height: Int,
        additionalInputs: List<RosenBox> = emptyList(),
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "vault-service",
    ): ChainTransaction {
        val vault = indexer.vaults[vaultId]?.box ?: error("untracked vault")
        val announcedHeight = vault.long(7)
        require(outputs.isNotEmpty()) { "withdrawal requires at least one output" }
        require(announcedHeight > 0L) { "withdrawal is not announced" }
        require(height.toLong() - announcedHeight > indexer.manifest.timing.withdrawalDelay) { "withdrawal delay has not elapsed" }
        val transaction = ChainTransaction(
            transactionId, height, listOf(vault) + additionalInputs, emptyList(), outputs,
            context = mapOf(0 to mapOf(0 to byteArrayOf(70))),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, vaultId.hexToBytes())
        return transaction
    }

    fun commit(
        indexer: RosenIndexer,
        terms: RosenDealTerms,
        serviceSignature: ByteArray,
        quorum: QuorumStamp,
        updatedTree: ByteArray,
        avlProof: ByteArray,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "vault-service",
    ): ChainTransaction {
        val vault = indexer.vaults[terms.vaultId.toHex()]?.box ?: error("untracked vault")
        val announcedHeight = vault.long(7)
        require(vault.longs(8)[1] == 0L) { "vault is frozen" }
        require(announcedHeight == 0L || height.toLong() <= announcedHeight + indexer.manifest.timing.withdrawalCommitGrace) {
            "withdrawal commit grace has elapsed"
        }
        val encoded = terms.encode()
        val dealErg = indexer.manifest.dealMinNanoErg + terms.maxDisputeNanoErg + indexer.manifest.settlementReserve
        val vaultOut = vault.copy(
            id = "$transactionId:0",
            value = vault.value - dealErg,
            creationHeight = height,
            tokens = listOf(
                vault.tokens[0], vault.tokens[1].copy(amount = vault.tokens[1].amount - terms.payoutAmount),
                vault.tokens[2].copy(amount = vault.tokens[2].amount - 1),
            ),
            registers = vault.registers + (5 to TreeValue(updatedTree)) + (6 to LongValue(terms.nonce)) +
                (8 to LongsValue(listOf(vault.longs(8)[0] + terms.payoutAmount, vault.longs(8)[1]))),
        )
        val deal = RosenBox(
            id = "$transactionId:1",
            scriptHash = indexer.manifest.dealScriptHash,
            value = dealErg,
            creationHeight = height,
            tokens = listOf(RosenToken(vault.token(2).id, 1), RosenToken(vault.token(1).id, terms.payoutAmount)),
            registers = mapOf(
                4 to BytesValue(terms.dealId), 5 to BytesValue(terms.backupRecipientHash),
                6 to BytesListValue(listOf(terms.vaultId, terms.sourcePoolId, terms.destinationPoolId, vault.bytes(9), indexer.manifest.uiRecipientHash)),
                7 to LongsValue(listOf(terms.nonce, terms.payoutAmount, height.toLong(), 0, 0, terms.maxDisputeNanoErg, 0)),
                8 to BytesValue(ByteArray(0)),
            ),
        )
        val trackers = listOf(terms.sourcePoolId, terms.destinationPoolId, vault.bytes(9)).distinctBy { it.toHex() }
            .map { indexer.pools[it.toHex()]?.box ?: error("untracked pool") }
        val transaction = ChainTransaction(
            transactionId, height, listOf(vault), trackers, listOf(vaultOut, deal),
            context = mapOf(0 to mapOf(0 to byteArrayOf(0), 1 to encoded, 2 to serviceSignature, 3 to quorum.indices, 5 to avlProof, 7 to byteArrayOf(1))),
            signatureLists = mapOf(0 to mapOf(4 to quorum.signatures)),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, terms.dealId)
        return transaction
    }

    fun sourceReport(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        eventDigest: ByteArray,
        reportHeight: Long,
        quorum: QuorumStamp,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "vault-service",
    ): ChainTransaction {
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.sourceReportActionNft } ?: error("untracked report action")
        val numbers = deal.longs(7).toMutableList().also { it[3] = 1; it[4] = reportHeight + indexer.manifest.timing.serviceTimeout }
        val dealOut = deal.copy(id = "$transactionId:0", creationHeight = height, registers = deal.registers + (7 to LongsValue(numbers)))
        val actionOut = action.copy(id = "$transactionId:1", creationHeight = height)
        val transaction = ChainTransaction(
            transactionId, height, listOf(deal, feeInput, action), listOf(indexer.pools[deal.byteLists(6)[1].toHex()]?.box ?: error("untracked pool")),
            listOf(dealOut, actionOut),
            context = mapOf(0 to mapOf(
                0 to byteArrayOf(1), 1 to byteArrayOf(0), 2 to eventDigest,
                3 to ByteBuffer.allocate(8).putLong(reportHeight).array(), 4 to quorum.indices, 6 to byteArrayOf(0),
            )),
            signatureLists = mapOf(0 to mapOf(5 to quorum.signatures)),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }

    fun openDispute(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        reportKind: Int,
        updatedTrackerTree: ByteArray,
        avlProof: ByteArray,
        treeMode: Int,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        require(reportKind == 0 || reportKind == 1)
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.openDisputeActionNft } ?: error("untracked dispute action")
        val vault = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box ?: error("untracked vault")
        val pool = indexer.pools[deal.byteLists(6)[if (reportKind == 0) 1 else 2].toHex()] ?: error("untracked pool")
        val origin = deal.originId()
        val flag = if (reportKind == 0) 1L else 2L
        val dealOut = deal.copy(
            id = "$transactionId:0", value = deal.value - indexer.manifest.disputeMinNanoErg, creationHeight = height,
            registers = deal.registers + (7 to LongsValue(deal.longs(7).toMutableList().also { it[6] += flag })) + (8 to BytesValue(origin)),
        )
        val trackerOut = pool.box.copy(
            id = "$transactionId:1", creationHeight = height,
            tokens = listOf(pool.box.tokens[0], pool.box.tokens[1].copy(amount = pool.box.tokens[1].amount - 1)) + pool.box.tokens.drop(2),
            registers = pool.box.registers + (5 to TreeValue(updatedTrackerTree)),
        )
        val dispute = RosenBox(
            "$transactionId:2", indexer.manifest.disputeScriptHash, indexer.manifest.disputeMinNanoErg, height,
            listOf(RosenToken(pool.box.token(1).id, 1)),
            mapOf(
                4 to BytesValue(origin), 5 to BytesValue(deal.byteLists(6)[0] + java.nio.ByteBuffer.allocate(8).putLong(deal.longs(7)[0]).array()),
                6 to LongsValue(listOf(height.toLong(), height + indexer.manifest.timing.votingPeriod, reportKind.toLong(), 0, 0)),
                7 to BytesListValue(listOf(pool.box.token(0).id.hexToBytes(), deal.bytes(4))),
                8 to BytesListValue(List(8) { ByteArray(0) }), 9 to BytesValue(ByteArray(0)),
            ),
        )
        val actionOut = action.copy(id = "$transactionId:3", creationHeight = height)
        val transaction = ChainTransaction(
            transactionId, height, listOf(deal, feeInput, action, pool.box), listOf(vault), listOf(dealOut, trackerOut, dispute, actionOut),
            context = mapOf(
                0 to mapOf(0 to byteArrayOf(13), 1 to byteArrayOf(reportKind.toByte()), 2 to byteArrayOf(2), 3 to avlProof, 4 to byteArrayOf(treeMode.toByte()), 6 to byteArrayOf(0), 12 to byteArrayOf(1)),
                2 to mapOf(0 to byteArrayOf(13)), 3 to mapOf(0 to byteArrayOf(13)),
            ),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }

    fun vote(
        indexer: RosenIndexer,
        dispute: RosenBox,
        permit: RosenBox,
        eventDigest: ByteArray,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "pool-operator",
    ): ChainTransaction {
        val pool = indexer.pools[dispute.byteLists(7)[0].toHex()] ?: error("untracked pool")
        val index = permit.long(6).toInt()
        val disputeOut = dispute.copy(
            id = "$transactionId:0", creationHeight = height,
            registers = dispute.registers + (8 to BytesListValue(dispute.byteLists(8).mapIndexed { i, old -> if (i == index) eventDigest else old })),
        )
        val permitOut = permit.copy(id = "$transactionId:1", creationHeight = height)
        val transaction = ChainTransaction(
            transactionId, height, listOf(dispute, permit), listOf(pool.box), listOf(disputeOut, permitOut),
            context = mapOf(0 to mapOf(0 to byteArrayOf(0), 1 to byteArrayOf(index.toByte()), 2 to eventDigest), 1 to mapOf(0 to byteArrayOf(1))),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, dispute.byteLists(7)[1])
        return transaction
    }

    fun finalizeDispute(
        indexer: RosenIndexer,
        dispute: RosenBox,
        paidDigest: ByteArray?,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        val result = if (paidDigest != null) 1L else 2L
        val output = dispute.copy(
            id = "$transactionId:0", creationHeight = height,
            registers = dispute.registers + (6 to LongsValue(dispute.longs(6).toMutableList().also { it[3] = result; it[4] = height.toLong() })) +
                (9 to BytesValue(paidDigest ?: ByteArray(0))),
        )
        val transaction = ChainTransaction(
            transactionId, height, listOf(dispute), emptyList(), listOf(output),
            context = mapOf(0 to mapOf(0 to byteArrayOf((result * 10).toByte()), 1 to (paidDigest ?: ByteArray(0)))),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, dispute.byteLists(7)[1])
        return transaction
    }

    fun sourceDisputeReport(
        indexer: RosenIndexer,
        deal: RosenBox,
        dispute: RosenBox,
        feeInput: RosenBox,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.sourceReportActionNft } ?: error("untracked report action")
        val pool = indexer.pools[deal.byteLists(6)[1].toHex()] ?: error("untracked pool")
        val finalHeight = dispute.longs(6)[4]
        val dealOut = deal.copy(
            id = "$transactionId:0", creationHeight = height,
            registers = deal.registers + (7 to LongsValue(deal.longs(7).toMutableList().also { it[3] = 1; it[4] = finalHeight + indexer.manifest.timing.serviceTimeout })),
        )
        val trackerOut = pool.box.copy(
            id = "$transactionId:2", value = pool.box.value + dispute.value, creationHeight = height,
            tokens = listOf(pool.box.tokens[0], pool.box.tokens[1].copy(amount = pool.box.tokens[1].amount + 1)) + pool.box.tokens.drop(2),
        )
        val actionOut = action.copy(id = "$transactionId:1", creationHeight = height)
        val transaction = ChainTransaction(
            transactionId, height, listOf(deal, feeInput, action, pool.box, dispute), emptyList(), listOf(dealOut, actionOut, trackerOut),
            context = mapOf(
                0 to mapOf(0 to byteArrayOf(1), 1 to byteArrayOf(1), 2 to dispute.bytes(9),
                    3 to java.nio.ByteBuffer.allocate(8).putLong(finalHeight).array(), 6 to byteArrayOf(0)),
                2 to mapOf(0 to byteArrayOf(1)), 3 to mapOf(0 to byteArrayOf(21), 1 to byteArrayOf(2)), 4 to mapOf(0 to byteArrayOf(30), 1 to byteArrayOf(2)),
            ),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }

    fun serviceMerge(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        eventDigest: ByteArray,
        reportHeight: Long,
        quorum: QuorumStamp,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction = serviceMergeTransaction(indexer, deal, feeInput, eventDigest, reportHeight, quorum, null, transactionId, height, traceSink, traceActor)

    fun serviceMergeDispute(
        indexer: RosenIndexer,
        deal: RosenBox,
        dispute: RosenBox,
        feeInput: RosenBox,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction = serviceMergeTransaction(indexer, deal, feeInput, dispute.bytes(9), dispute.longs(6)[4], null, dispute, transactionId, height, traceSink, traceActor)

    fun noDealMerge(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        transactionId: String,
        height: Int,
        dispute: RosenBox? = null,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.noDealMergeActionNft } ?: error("untracked no-deal action")
        val vault = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box ?: error("untracked vault")
        val pool = indexer.pools[deal.byteLists(6)[1].toHex()]?.box
        val payout = deal.longs(7)[1]
        val vaultOut = vault.copy(
            id = "$transactionId:0", value = vault.value + deal.value, creationHeight = height,
            tokens = listOf(vault.tokens[0], vault.tokens[1].copy(amount = vault.tokens[1].amount + payout), vault.tokens[2].copy(amount = vault.tokens[2].amount + 1)),
            registers = vault.registers + (8 to LongsValue(listOf(vault.longs(8)[0] - payout, vault.longs(8)[1]))),
        )
        val outputs = mutableListOf(vaultOut)
        val inputs = mutableListOf(vault, deal, action)
        val actionIndex = 1
        outputs += action.copy(id = "$transactionId:$actionIndex", creationHeight = height)
        if (dispute != null) {
            val sourcePool = pool ?: error("untracked source pool")
            inputs += sourcePool
            inputs += dispute
            outputs += sourcePool.copy(
                id = "$transactionId:2", value = sourcePool.value + dispute.value, creationHeight = height,
                tokens = listOf(sourcePool.tokens[0], sourcePool.tokens[1].copy(amount = sourcePool.tokens[1].amount + 1)) + sourcePool.tokens.drop(2),
            )
        }
        inputs += feeInput
        val context = mutableMapOf(0 to mapOf(0 to byteArrayOf((20 + actionIndex).toByte()), 1 to byteArrayOf(0)))
        if (dispute != null) {
            context[3] = mapOf(0 to byteArrayOf(21), 1 to byteArrayOf(2))
            context[4] = mapOf(0 to byteArrayOf(30), 1 to byteArrayOf(2))
        }
        val transaction = ChainTransaction(transactionId, height, inputs, emptyList(), outputs, context)
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }

    fun userPayout(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        transactionId: String,
        height: Int,
        dispute: RosenBox? = null,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.userPayoutActionNft } ?: error("untracked payout action")
        val vault = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box ?: error("untracked vault")
        val source = indexer.pools[deal.byteLists(6)[1].toHex()]?.box ?: error("untracked source pool")
        val destination = indexer.pools[deal.byteLists(6)[2].toHex()]?.box ?: error("untracked destination pool")
        val attestation = indexer.pools[deal.byteLists(6)[3].toHex()]?.box ?: error("untracked attestation pool")
        val payout = deal.longs(7)[1]
        val poolFee = payout * 20 / 10000
        val attestationFee = payout * 5 / 10000
        val uiFee = payout * (2 * indexer.manifest.uiFeeBps) / 10000
        val backupAmount = payout - 2 * poolFee - attestationFee - uiFee
        val vaultOut = vault.copy(
            id = "$transactionId:0", value = vault.value + deal.value - 5 * indexer.manifest.feeOutputNanoErg, creationHeight = height,
            tokens = listOf(vault.tokens[0], vault.tokens[1], vault.tokens[2].copy(amount = vault.tokens[2].amount + 1)),
            registers = vault.registers + (8 to LongsValue(listOf(vault.longs(8)[0] - payout, vault.longs(8)[1]))),
        )
        val recipients = listOf(source.bytes(7), destination.bytes(7), attestation.bytes(7), deal.byteLists(6)[4], deal.bytes(5))
        val amounts = listOf(poolFee, poolFee, attestationFee, uiFee, backupAmount)
        val outputs = mutableListOf(vaultOut)
        recipients.forEachIndexed { index, recipient ->
            outputs += RosenBox("$transactionId:${index + 1}", recipient.toHex(), indexer.manifest.feeOutputNanoErg, height, listOf(RosenToken(deal.token(1).id, amounts[index])), emptyMap())
        }
        val inputs = mutableListOf(vault, deal, action)
        val actionIndex = 6
        outputs += action.copy(id = "$transactionId:$actionIndex", creationHeight = height)
        if (dispute != null) {
            inputs += destination
            inputs += dispute
            outputs += destination.copy(
                id = "$transactionId:7", value = destination.value + dispute.value, creationHeight = height,
                tokens = listOf(destination.tokens[0], destination.tokens[1].copy(amount = destination.tokens[1].amount + 1)) + destination.tokens.drop(2),
            )
        }
        inputs += feeInput
        val dataInputs = if (dispute == null) listOf(source, destination, attestation).distinctBy { it.token(0).id } else listOf(source, attestation).distinctBy { it.token(0).id }
        val context = mutableMapOf<Int, Map<Int, ByteArray>>()
        context[0] = mapOf(
            0 to byteArrayOf((40 + actionIndex).toByte()), 1 to byteArrayOf(0), 2 to byteArrayOf(1), 3 to byteArrayOf(2),
            4 to byteArrayOf(3), 5 to byteArrayOf(4), 6 to byteArrayOf(5),
        )
        if (dispute != null) {
            context[3] = mapOf(0 to byteArrayOf(26), 1 to byteArrayOf(7))
            context[4] = mapOf(0 to byteArrayOf(30), 1 to byteArrayOf(7))
        }
        val transaction = ChainTransaction(transactionId, height, inputs, dataInputs, outputs, context)
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }

    fun burnDispute(
        indexer: RosenIndexer,
        dispute: RosenBox,
        collectorOutput: RosenBox,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "relayer",
    ): ChainTransaction {
        require(collectorOutput.tokens.isEmpty())
        val transaction = ChainTransaction(
            transactionId, height, listOf(dispute), emptyList(), listOf(collectorOutput),
            context = mapOf(0 to mapOf(0 to byteArrayOf(40))),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, dispute.byteLists(7)[1])
        return transaction
    }

    fun dissolvePool(
        indexer: RosenIndexer,
        poolNftId: String,
        feeInput: RosenBox,
        quorum: QuorumStamp,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        traceActor: String = "pool-operator",
    ): ChainTransaction {
        val pool = indexer.pools[poolNftId] ?: error("untracked pool")
        require(pool.formed) { "pool must be formed before dissolution" }
        val tracker = pool.box
        val trackerIdBytes = runCatching { tracker.id.hexToBytes() }.getOrNull()
        require(trackerIdBytes != null && trackerIdBytes.size == 32) { "tracker box id must be a 32-byte hex id" }
        val action = indexer.actions.values.firstOrNull {
            it.tokens.firstOrNull()?.id == indexer.manifest.dissolveActionNft
        } ?: error("untracked dissolve action")
        val keys = tracker.byteLists(4)
        require(keys.size == 8 && keys.all { it.size == 33 }) { "pool must have eight operator keys" }
        val params = tracker.longs(6)
        val rsnTokenId = tracker.bytes(8).toHex()
        val operatorRsnStake = params[3]
        val feeRecipientHash = tracker.bytes(7).toHex()
        val permits = (0..7).map { index -> pool.permits[index] ?: error("untracked permit $index") }
        val message = RosenProtocol.dissolveMessage(poolNftId.hexToBytes(), trackerIdBytes)
        val quorumValid = quorum.indices.size == 5 && quorum.signatures.size == 5 &&
            (0 until 4).all { quorum.indices[it] < quorum.indices[it + 1] } &&
            quorum.indices.indices.all { index ->
                val operatorIndex = quorum.indices[index].toInt()
                operatorIndex in keys.indices && RosenSchnorr.verify(keys[operatorIndex], message, quorum.signatures[index])
            }
        require(quorumValid) { "dissolution requires five sorted valid operator signatures" }

        val outputs = mutableListOf<RosenBox>()
        permits.forEachIndexed { index, permit ->
            outputs += RosenBox(
                id = "$transactionId:$index",
                scriptHash = SigmaBridge.p2pkScriptHash(keys[index]).toHex(),
                value = permit.value,
                creationHeight = height,
                tokens = listOf(RosenToken(rsnTokenId, operatorRsnStake)),
                registers = emptyMap(),
            )
        }
        outputs += RosenBox(
            id = "$transactionId:8",
            scriptHash = feeRecipientHash,
            value = tracker.value,
            creationHeight = height,
            tokens = emptyList(),
            registers = emptyMap(),
        )
        val inputs = listOf(tracker, feeInput, action) + permits
        val context = mapOf(0 to mapOf(0 to byteArrayOf(30), 1 to quorum.indices))
        val signatureLists = mapOf(0 to mapOf(2 to quorum.signatures))
        val transaction = ChainTransaction(
            transactionId, height, inputs, emptyList(), outputs, context, signatureLists,
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, poolNftId.hexToBytes())
        return transaction
    }

    private fun serviceMergeTransaction(
        indexer: RosenIndexer,
        deal: RosenBox,
        feeInput: RosenBox,
        eventDigest: ByteArray,
        reportHeight: Long,
        quorum: QuorumStamp?,
        dispute: RosenBox?,
        transactionId: String,
        height: Int,
        traceSink: TraceSink,
        traceActor: String,
    ): ChainTransaction {
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.serviceMergeActionNft } ?: error("untracked merge action")
        val vault = indexer.vaults[deal.byteLists(6)[0].toHex()]?.box ?: error("untracked vault")
        val source = indexer.pools[deal.byteLists(6)[1].toHex()]?.box ?: error("untracked source pool")
        val destination = indexer.pools[deal.byteLists(6)[2].toHex()]?.box ?: error("untracked destination pool")
        val attestation = indexer.pools[deal.byteLists(6)[3].toHex()]?.box ?: error("untracked attestation pool")
        val payout = deal.longs(7)[1]
        val poolFee = payout * 5 / 10000
        val uiFee = payout * indexer.manifest.uiFeeBps / 10000
        val totalFee = 3 * poolFee + uiFee
        val vaultOut = vault.copy(
            id = "$transactionId:0", value = vault.value + deal.value - 4 * indexer.manifest.feeOutputNanoErg, creationHeight = height,
            tokens = listOf(
                vault.tokens[0], vault.tokens[1].copy(amount = vault.tokens[1].amount + payout - totalFee), vault.tokens[2].copy(amount = vault.tokens[2].amount + 1),
            ),
            registers = vault.registers + (8 to LongsValue(listOf(vault.longs(8)[0] - payout, vault.longs(8)[1]))),
        )
        val recipients = listOf(source.bytes(7), destination.bytes(7), attestation.bytes(7), deal.byteLists(6)[4])
        val amounts = listOf(poolFee, poolFee, poolFee, uiFee)
        val fees = recipients.mapIndexed { index, recipient ->
            RosenBox("$transactionId:${index + 1}", recipient.toHex(), indexer.manifest.feeOutputNanoErg, height, listOf(RosenToken(deal.token(1).id, amounts[index])), emptyMap())
        }
        val actionOut = action.copy(id = "$transactionId:5", creationHeight = height)
        val outputs = mutableListOf(vaultOut).apply { addAll(fees); add(actionOut) }
        val disputeForm = dispute != null
        if (disputeForm) {
            outputs += destination.copy(
                id = "$transactionId:6", value = destination.value + dispute!!.value, creationHeight = height,
                tokens = listOf(destination.tokens[0], destination.tokens[1].copy(amount = destination.tokens[1].amount + 1)) + destination.tokens.drop(2),
            )
        }
        val inputs = if (disputeForm) listOf(vault, deal, action, destination, dispute!!, feeInput) else listOf(vault, deal, action, feeInput)
        val dataInputs = if (disputeForm) {
            listOf(source, attestation).distinctBy { it.token(0).id }
        } else {
            listOf(source, destination, attestation).distinctBy { it.token(0).id }
        }
        val context = mutableMapOf(
            0 to byteArrayOf(35), 1 to byteArrayOf(if (disputeForm) 1 else 0), 2 to eventDigest,
            3 to java.nio.ByteBuffer.allocate(8).putLong(reportHeight).array(), 6 to byteArrayOf(0),
            7 to byteArrayOf(1), 8 to byteArrayOf(2), 9 to byteArrayOf(3), 10 to byteArrayOf(4),
        )
        if (!disputeForm) context[4] = quorum!!.indices
        val inputContexts = mutableMapOf(0 to context, 2 to mapOf(0 to byteArrayOf(35)))
        if (disputeForm) {
            inputContexts[3] = mapOf(0 to byteArrayOf(25), 1 to byteArrayOf(1))
            inputContexts[4] = mapOf(0 to byteArrayOf(30), 1 to byteArrayOf(6))
        }
        val transaction = ChainTransaction(
            transactionId, height, inputs, dataInputs, outputs, inputContexts,
            signatureLists = if (disputeForm) emptyMap() else mapOf(0 to mapOf(5 to quorum!!.signatures)),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, traceActor, deal.bytes(4))
        return transaction
    }
}
