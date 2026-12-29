package p2pgate.rosen.monitor

import java.math.BigInteger
import p2pgate.rosen.offchain.AttestationOperator
import p2pgate.rosen.offchain.BytesListValue
import p2pgate.rosen.offchain.BytesValue
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.GroupValue
import p2pgate.rosen.offchain.InMemorySafetyStore
import p2pgate.rosen.offchain.LongValue
import p2pgate.rosen.offchain.LongsValue
import p2pgate.rosen.offchain.OperatorResult
import p2pgate.rosen.offchain.PaymentOperator
import p2pgate.rosen.offchain.PaymentRequest
import p2pgate.rosen.offchain.PreDealRequest
import p2pgate.rosen.offchain.RosenBox
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenIndexerSnapshot
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.RosenToken
import p2pgate.rosen.offchain.RosenTransactionFactory
import p2pgate.rosen.offchain.TreeValue
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.StampEvents
import p2pgate.rosen.offchain.toHex

class MonitorFixture(
    val store: MonitorStore = InMemoryMonitorStore(testMonitorManifest(), 1),
) {
    val manifest = store.manifest
    val indexer = RosenIndexer(manifest)
    val snapshots = mutableMapOf<Int, RosenIndexerSnapshot>()
    private val owner = BigInteger.valueOf(100)
    private val operators = List(8) { BigInteger.valueOf(it + 1L) }
    val poolId = "aa".repeat(32)
    val vaultId = "bb".repeat(32)
    private val collateralId = "cc".repeat(32)
    private val dealTokenId = "dd".repeat(32)

    fun bootstrap() {
        submit(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis()) + actionBoxes()))
        repeat(8) { index -> submit(admitTransaction(index)) }
        submit(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), listOf(vaultGenesis())))
    }

    fun commit(
        nonce: Long = 0,
        height: Int = 21,
        sourceVaultId: String = vaultId,
        sourceChain: Int = 1,
        sourceAsset: ByteArray = ByteArray(32) { 21 },
        sourceAmount: Long = 100_000,
        destinationChain: Int = 2,
        destinationAsset: ByteArray = ByteArray(32) { 22 },
        minimumReceiveAmount: Long = 95_000,
        change: (ChainTransaction) -> ChainTransaction = { it },
    ): ChainTransaction {
        val terms = terms(nonce, sourceVaultId, sourceChain, sourceAsset, sourceAmount, destinationChain, destinationAsset, minimumReceiveAmount)
        val encoded = terms.encode()
        val request = PreDealRequest(encoded, RosenSchnorr.sign(owner, RosenProtocol.serviceMessage(encoded)), 1000)
        val events = operators.mapIndexed { index, secret ->
            val result = AttestationOperator(indexer, InMemorySafetyStore(), poolId.hexToBytes(), index, secret).attest(request, 100)
            val stamp = (result as OperatorResult.Accepted).value
            StampEvents.preDeal(secret, 100, stamp, terms.dealId.toHex())
        }
        val quorum = StampEvents.collectPreDeal(events, manifest.deploymentId, poolId.hexToBytes(), sourceVaultId.hexToBytes(), nonce, terms.dealId, operators.map(RosenSchnorr::publicKey), 100)!!
        return submit(change(RosenTransactionFactory.commit(indexer, terms, request.serviceSignature, quorum, ByteArray(33) { 1 }, byteArrayOf(1), "commit-$height", height)))
    }

    fun addVault(secondVaultId: String, height: Int) {
        submit(ChainTransaction("vaultGenesis-$secondVaultId", height, listOf(funding()), emptyList(), listOf(vaultGenesis(secondVaultId))))
    }

    fun sourceReport(deal: RosenBox = deal()): ChainTransaction {
        val digest = ByteArray(32) { 9 }
        val height = 1021L
        val events = paymentEvents(deal, 0, digest, height, 1100)
        val quorum = StampEvents.collectPayment(events, manifest.deploymentId, poolId.hexToBytes(), deal.bytes(4), 0, digest, height, operators.map(RosenSchnorr::publicKey))!!
        return submit(RosenTransactionFactory.sourceReport(indexer, deal, funding(), digest, height, quorum, "sourceReport", 1021))
    }

    fun serviceMerge(deal: RosenBox = deal()): ChainTransaction {
        val digest = ByteArray(32) { 10 }
        val height = 1220L
        val events = paymentEvents(deal, 1, digest, height, 1220)
        val quorum = StampEvents.collectPayment(events, manifest.deploymentId, poolId.hexToBytes(), deal.bytes(4), 1, digest, height, operators.map(RosenSchnorr::publicKey))!!
        return submit(RosenTransactionFactory.serviceMerge(indexer, deal, funding(), digest, height, quorum, "serviceMerge", 1220))
    }

    fun noDealMerge(height: Int = 382, withDispute: Boolean = false): ChainTransaction = submit(RosenTransactionFactory.noDealMerge(
        indexer, deal(), funding(), "noDeal-$height", height, if (withDispute) indexer.disputes.values.single().box else null,
    ))

    fun userPayout(height: Int = 1202, withDispute: Boolean = false): ChainTransaction = submit(RosenTransactionFactory.userPayout(
        indexer, deal(), funding(), "payout-$height", height, if (withDispute) indexer.disputes.values.single().box else null,
    ))

    fun openDispute(kind: Int, height: Int, change: (ChainTransaction) -> ChainTransaction = { it }): ChainTransaction = submit(change(RosenTransactionFactory.openDispute(
        indexer, deal(), funding(), kind, ByteArray(33) { 1 }, byteArrayOf(1), 0, "open-$kind", height,
    )))

    fun vote(count: Int, startHeight: Int, digest: ByteArray = ByteArray(32) { 9 }) {
        repeat(count) { index ->
            val dispute = indexer.disputes.values.single().box
            val permit = indexer.pools.getValue(poolId).permits.getValue(index)
            submit(RosenTransactionFactory.vote(indexer, dispute, permit, digest, "vote-$startHeight-$index", startHeight + index))
        }
    }

    fun finalize(paid: Boolean, height: Int): ChainTransaction = submit(RosenTransactionFactory.finalizeDispute(
        indexer, indexer.disputes.values.single().box, if (paid) ByteArray(32) { 9 } else null, "finalize-$height", height,
    ))

    fun sourceDisputeReport(height: Int): ChainTransaction = submit(RosenTransactionFactory.sourceDisputeReport(
        indexer, deal(), indexer.disputes.values.single().box, funding(), "disputeReport", height,
    ))

    fun serviceMergeDispute(height: Int): ChainTransaction = submit(RosenTransactionFactory.serviceMergeDispute(
        indexer, deal(), indexer.disputes.values.single().box, funding(), "mergeDestination-$height", height,
    ))

    fun announceWithdrawal(height: Int, change: (ChainTransaction) -> ChainTransaction = { it }): ChainTransaction =
        submit(change(RosenTransactionFactory.announceWithdrawal(indexer, vaultId, "announce-$height", height)))

    fun completeWithdrawal(height: Int, change: (ChainTransaction) -> ChainTransaction = { it }): ChainTransaction {
        val vault = indexer.vaults.getValue(vaultId).box
        val recipient = RosenBox("withdraw-recipient-$height", "other", vault.value, height, vault.tokens, emptyMap())
        return submit(change(RosenTransactionFactory.completeWithdrawal(indexer, vaultId, listOf(recipient), "withdraw-$height", height)))
    }

    fun reject(transaction: ChainTransaction) {
        check(!indexer.apply(transaction)) { "transaction ${transaction.id} was unexpectedly accepted" }
        store.recordBlock(ChainBlock("block-${transaction.height}", "block-${transaction.height - 1}", transaction.height, listOf(transaction)), indexer.snapshot())
        snapshots[transaction.height] = indexer.snapshot()
    }

    /** Records a block with one plain transfer of [input], which no protocol rule recognizes. */
    fun transfer(height: Int, input: RosenBox = funding()) =
        reject(ChainTransaction("transfer-$height", height, listOf(input), emptyList(), listOf(funding())))

    fun rollback(height: Int) {
        indexer.restore(snapshots.getValue(height))
        store.rollbackTo(height, snapshots.getValue(height))
    }

    fun deal() = indexer.deals.values.single().box

    fun deal(dealId: String) = indexer.deals.values.single { it.box.bytes(4).toHex() == dealId }.box

    private fun submit(transaction: ChainTransaction): ChainTransaction {
        transaction.outputs.forEach { output ->
            val token = output.tokens.firstOrNull() ?: return@forEach
            if (token.amount == 1L && manifest.actionScripts[token.id] == output.scriptHash) indexer.registerActionGenesis(output, token.id)
        }
        check(indexer.apply(transaction)) { "transaction ${transaction.id} was rejected" }
        store.recordBlock(ChainBlock("block-${transaction.height}", "block-${transaction.height - 1}", transaction.height, listOf(transaction)), indexer.snapshot())
        snapshots[transaction.height] = indexer.snapshot()
        return transaction
    }

    private fun paymentEvents(deal: RosenBox, kind: Int, digest: ByteArray, height: Long, timestamp: Long) = operators.mapIndexed { index, secret ->
        val request = PaymentRequest(deal.bytes(4), kind, digest, height, height, timestamp, "ab".repeat(32), timestamp + 100)
        val result = PaymentOperator(indexer, InMemorySafetyStore(), poolId.hexToBytes(), index, secret).attest(request)
        val stamp = (result as OperatorResult.Accepted).value
        StampEvents.payment(secret, timestamp, stamp, deal.bytes(4).toHex())
    }

    private fun terms(
        nonce: Long = 0,
        sourceVaultId: String = vaultId,
        sourceChain: Int = 1,
        sourceAsset: ByteArray = ByteArray(32) { 21 },
        sourceAmount: Long = 100_000,
        destinationChain: Int = 2,
        destinationAsset: ByteArray = ByteArray(32) { 22 },
        minimumReceiveAmount: Long = 95_000,
    ) = RosenDealTerms(
        sourceVaultId.hexToBytes(), nonce, sourceChain, sourceAsset, ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 7 },
        sourceAmount, destinationChain, destinationAsset, ByteArray(32) { 3 }, minimumReceiveAmount, 100,
        poolId.hexToBytes(), poolId.hexToBytes(), 10_000, 2_000_000,
    )

    private fun poolGenesis() = RosenBox(
        "pool0", "pool", 2_000_000, 1,
        listOf(RosenToken(poolId, 1), RosenToken("ab".repeat(32), 100_000_000), RosenToken("cd".repeat(32), 8)),
        mapOf(
            4 to BytesListValue(List(8) { ByteArray(0) }), 5 to TreeValue(ByteArray(33)),
            6 to LongsValue(listOf(0, 5, 180, 50_000, 500_000_000)), 7 to BytesValue(ByteArray(32) { 11 }),
            8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
            9 to BytesListValue(listOf("cd".repeat(32).hexToBytes(), "ab".repeat(32).hexToBytes())),
        ),
    )

    private fun actionBoxes() = listOf(
        "admit" to "admitScript", "report" to "reportScript", "open" to "openScript", "merge" to "mergeScript",
        "no-deal" to "noDealScript", "payout" to "payoutScript",
    ).mapIndexed { index, (nft, script) -> RosenBox("action$index", script, 1_000_000, 1, listOf(RosenToken(nft, 1)), emptyMap()) }

    private fun admitTransaction(index: Int): ChainTransaction {
        val pool = indexer.pools.getValue(poolId)
        val action = indexer.actions.values.single { it.token(0).id == "admit" }
        val key = RosenSchnorr.publicKey(operators[index])
        val keys = pool.box.byteLists(4).mapIndexed { i, old -> if (i == index) key else old }
        val output = pool.box.copy(
            id = "pool${index + 1}", creationHeight = index + 2,
            tokens = pool.box.tokens.take(2) + if (index < 7) listOf(pool.box.tokens[2].copy(amount = 7L - index)) else emptyList(),
            registers = pool.box.registers + (4 to BytesListValue(keys)) + (6 to LongsValue(pool.box.longs(6).mapIndexed { i, value -> if (i == 0) index + 1L else value })),
        )
        val permit = RosenBox(
            "permit$index", "permit", 501_000_000, index + 2,
            listOf(RosenToken("cd".repeat(32), 1), RosenToken(manifest.rsnTokenId, 50_000)),
            mapOf(4 to BytesValue(key), 5 to BytesValue(poolId.hexToBytes()), 6 to LongValue(index.toLong())),
        )
        return ChainTransaction(
            "admit$index", index + 2, listOf(pool.box, action), emptyList(), listOf(output, permit, action.copy(id = "admit${index + 1}")),
            context = mapOf(0 to mapOf(1 to byteArrayOf(index.toByte()), 2 to key, 3 to byteArrayOf(1))),
        )
    }

    private fun vaultGenesis(sourceVaultId: String = vaultId) = RosenBox(
        "vault0-$sourceVaultId", "vault", 20_000_000, 20,
        listOf(RosenToken(sourceVaultId, 1), RosenToken(collateralId, 1_000_000), RosenToken(if (sourceVaultId == vaultId) dealTokenId else "f0".repeat(32), 100)),
        mapOf(
            4 to GroupValue(RosenSchnorr.publicKey(owner)), 5 to TreeValue(ByteArray(33)), 6 to LongValue(-1),
            7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
        ),
    )

    private fun funding() = RosenBox("funding-${System.nanoTime()}", "other", 1_000_000_000, 1, emptyList(), emptyMap())
}

fun testMonitorManifest() = DeploymentManifest(
    deploymentId = ByteArray(32) { 4 },
    poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal", disputeScriptHash = "dispute", permitScriptHash = "permit",
    actionScripts = mapOf(
        "admit" to "admitScript", "report" to "reportScript", "open" to "openScript", "merge" to "mergeScript",
        "no-deal" to "noDealScript", "payout" to "payoutScript",
    ),
    admitOperatorActionNft = "admit", sourceReportActionNft = "report", openDisputeActionNft = "open", serviceMergeActionNft = "merge",
    noDealMergeActionNft = "no-deal", userPayoutActionNft = "payout",
    operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33), vaultEmptyTree = ByteArray(33),
    dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
    vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
    uiRecipientHash = ByteArray(32) { 8 },
)
