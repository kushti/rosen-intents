package p2pgate.rosen.offchain

import java.math.BigInteger

object RosenDeploymentFactory {
    fun poolGenesis(
        manifest: DeploymentManifest,
        pool: RosenPoolDeployment,
        fundingInputs: List<RosenBox>,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
    ): ChainTransaction {
        require(fundingInputs.isNotEmpty())
        val output = RosenBox(
            id = "$transactionId:0",
            scriptHash = manifest.poolScriptHash,
            value = manifest.trackerMinNanoErg,
            creationHeight = height,
            tokens = listOf(
                RosenToken(pool.poolNftId, 1),
                RosenToken(pool.disputeTokenId, manifest.initialDisputeTokens),
                RosenToken(pool.operatorTokenId, manifest.initialOperatorTokens),
            ),
            registers = mapOf(
                4 to BytesListValue(List(8) { ByteArray(0) }),
                5 to TreeValue(manifest.emptyTree),
                6 to LongsValue(listOf(0, 5, RosenContractTiming.VOTING_PERIOD, manifest.operatorRsnStake, manifest.operatorErgStake)),
                7 to BytesValue(pool.feeRecipientHash.hexToBytes()),
                8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
                9 to BytesListValue(listOf(pool.operatorTokenId.hexToBytes(), pool.disputeTokenId.hexToBytes())),
            ),
        )
        val transaction = ChainTransaction(transactionId, height, fundingInputs, emptyList(), listOf(output))
        recordChainTransaction(traceSink, transaction, manifest.deploymentId, "deployment", pool.poolNftId.hexToBytes())
        return transaction
    }

    fun vaultGenesis(
        manifest: DeploymentManifest,
        vault: RosenVaultDeployment,
        fundingInputs: List<RosenBox>,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
    ): ChainTransaction {
        require(fundingInputs.isNotEmpty())
        val output = RosenBox(
            id = "$transactionId:0",
            scriptHash = manifest.vaultScriptHash,
            value = vault.valueNanoErg,
            creationHeight = height,
            tokens = listOf(
                RosenToken(vault.vaultNftId, 1),
                RosenToken(vault.collateralTokenId, vault.collateralAmount),
                RosenToken(vault.dealTokenId, vault.maxDeals),
            ),
            registers = mapOf(
                4 to GroupValue(vault.ownerPublicKey.hexToBytes()),
                5 to TreeValue(manifest.vaultEmptyTree),
                6 to LongValue(-1),
                7 to LongValue(0),
                8 to LongsValue(listOf(0, 0)),
                9 to BytesValue(vault.attestationPoolNftId.hexToBytes()),
            ),
        )
        val transaction = ChainTransaction(transactionId, height, fundingInputs, emptyList(), listOf(output))
        recordChainTransaction(traceSink, transaction, manifest.deploymentId, "deployment", vault.vaultNftId.hexToBytes())
        return transaction
    }

    fun actionGenesis(
        manifest: DeploymentManifest,
        actionNftId: String,
        fundingInputs: List<RosenBox>,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
    ): ChainTransaction {
        val scriptHash = manifest.actionScripts.getValue(actionNftId)
        val output = RosenBox(
            "$transactionId:0", scriptHash, manifest.trackerMinNanoErg, height,
            listOf(RosenToken(actionNftId, 1)), emptyMap(),
        )
        val transaction = ChainTransaction(transactionId, height, fundingInputs, emptyList(), listOf(output))
        recordChainTransaction(traceSink, transaction, manifest.deploymentId, "deployment", actionNftId.hexToBytes())
        return transaction
    }

    fun admitOperator(
        indexer: RosenIndexer,
        poolNftId: String,
        fundingInput: RosenBox,
        operatorIndex: Int,
        operatorSecret: BigInteger,
        transactionId: String,
        height: Int,
        traceSink: TraceSink = NoOpTraceSink,
        operatorKey: ByteArray? = null,
    ): ChainTransaction {
        require(operatorIndex in 0..7)
        val pool = indexer.pools[poolNftId] ?: error("untracked pool")
        require(!pool.formed)
        val action = indexer.actions.values.firstOrNull { it.token(0).id == indexer.manifest.admitOperatorActionNft }
            ?: error("untracked admission action")
        val key = operatorKey ?: RosenSchnorr.publicKey(operatorSecret)
        require(pool.box.byteLists(4)[operatorIndex].isEmpty())
        require(pool.box.byteLists(4).none { it.contentEquals(key) })
        val keys = pool.box.byteLists(4).mapIndexed { index, old -> if (index == operatorIndex) key else old }
        val remainingOperatorTokens = pool.box.tokens[2].amount - 1
        require(remainingOperatorTokens >= 0) { "pool has no operator tokens left" }
        val trackerTokens = listOf(pool.box.tokens[0], pool.box.tokens[1]) +
            if (remainingOperatorTokens > 0) listOf(pool.box.tokens[2].copy(amount = remainingOperatorTokens)) else emptyList()
        val trackerOut = pool.box.copy(
            id = "$transactionId:0",
            creationHeight = height,
            tokens = trackerTokens,
            registers = pool.box.registers + (4 to BytesListValue(keys)) +
                (6 to LongsValue(pool.box.longs(6).toMutableList().also { it[0] += 1 })),
        )
        val permit = RosenBox(
            id = "$transactionId:1",
            scriptHash = indexer.manifest.permitScriptHash,
            value = indexer.manifest.permitMinNanoErg + indexer.manifest.operatorErgStake,
            creationHeight = height,
            tokens = listOf(
                RosenToken(pool.box.token(2).id, 1),
                RosenToken(indexer.manifest.rsnTokenId, indexer.manifest.operatorRsnStake),
            ),
            registers = mapOf(
                4 to BytesValue(key),
                5 to BytesValue(poolNftId.hexToBytes()),
                6 to LongValue(operatorIndex.toLong()),
                7 to LongValue(height.toLong()),
            ),
        )
        val actionOut = action.copy(id = "$transactionId:2", creationHeight = height)
        val context = mapOf(
            0 to byteArrayOf(2), 1 to byteArrayOf(operatorIndex.toByte()), 2 to key,
            3 to byteArrayOf(1), 12 to byteArrayOf(0),
        )
        val transaction = ChainTransaction(
            transactionId, height, listOf(pool.box, fundingInput, action), emptyList(), listOf(trackerOut, permit, actionOut),
            context = mapOf(0 to context, 2 to context),
        )
        recordChainTransaction(traceSink, transaction, indexer.manifest.deploymentId, "deployment", poolNftId.hexToBytes())
        return transaction
    }
}
