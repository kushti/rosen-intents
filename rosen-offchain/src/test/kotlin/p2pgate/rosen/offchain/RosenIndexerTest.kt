package p2pgate.rosen.offchain

import java.math.BigInteger
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeEach

class RosenIndexerTest {
    private val traceRecords = mutableListOf<TraceRecord>()
    private val traceSink = TraceSink { traceRecords += it }
    private val owner = BigInteger.valueOf(100)
    private val operators = List(8) { BigInteger.valueOf(it + 1L) }
    private val poolId = "aa".repeat(32)
    private val vaultId = "bb".repeat(32)
    private val collateralId = "cc".repeat(32)
    private val dealTokenId = "dd".repeat(32)
    private val manifest = DeploymentManifest(
        deploymentId = ByteArray(32) { 4 },
        poolScriptHash = "pool", vaultScriptHash = "vault", dealScriptHash = "deal", disputeScriptHash = "dispute", permitScriptHash = "permit",
        actionScripts = mapOf("admit" to "admitScript", "report" to "reportScript", "open" to "openScript", "merge" to "mergeScript"),
        admitOperatorActionNft = "admit", sourceReportActionNft = "report", openDisputeActionNft = "open", serviceMergeActionNft = "merge",
        operatorRsnStake = 50_000, operatorErgStake = 500_000_000, rsnTokenId = "ee".repeat(32), emptyTree = ByteArray(33), vaultEmptyTree = ByteArray(33),
        dealMinNanoErg = 1_000_000, disputeMinNanoErg = 1_000_000, settlementReserve = 5_000_000,
        vaultMinNanoErg = 1_000_000, trackerMinNanoErg = 1_000_000, permitMinNanoErg = 1_000_000,
        uiRecipientHash = ByteArray(32) { 8 },
    )

    @BeforeEach
    fun clearTraces() { traceRecords.clear() }

    @Test
    fun `tracks exact genesis formation commit and direct report`() {
        val indexer = RosenIndexer(manifest)
        assertTrue(indexer.apply(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis()))))
        assertFalse(indexer.pools.getValue(poolId).formed)
        indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
        indexer.registerActionGenesis(actionBox("report", "reportScript", "report0"), "report")
        indexer.registerActionGenesis(actionBox("merge", "mergeScript", "merge0"), "merge")
        repeat(8) { index -> assertTrue(indexer.apply(admitTransaction(indexer, index)), "admit $index") }
        assertTrue(indexer.pools.getValue(poolId).formed)
        assertEquals(8, indexer.pools.getValue(poolId).permits.size)

        assertTrue(indexer.apply(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), listOf(vaultGenesis()))))
        assertNotNull(indexer.vaults[vaultId])
        val commit = commitTransaction(indexer)
        assertTrue(indexer.apply(commit))
        val deal = indexer.deals.values.single().box
        assertEquals(0, indexer.vaults.getValue(vaultId).box.long(6))
        assertEquals(10_000, indexer.vaults.getValue(vaultId).box.longs(8)[0])

        assertTrue(indexer.apply(reportTransaction(indexer, deal)))
        val reported = indexer.deals.values.single().box
        assertEquals(1, reported.longs(7)[3])
        assertEquals(1201, reported.longs(7)[4])
        assertTrue(indexer.apply(mergeTransaction(indexer, reported)))
        assertEquals(0, indexer.deals.size)
        assertEquals(0, indexer.vaults.getValue(vaultId).box.longs(8)[0])
        assertEquals(999_980, indexer.vaults.getValue(vaultId).box.token(1).amount)
        assertEquals(100, indexer.vaults.getValue(vaultId).box.token(2).amount)
        assertEquals(24, traceRecords.count { it.message.transport == TraceTransport.WORKER })
        assertEquals(3, traceRecords.count { it.message.transport == TraceTransport.ERGO })
        assertEquals(1, traceRecords.map { it.message.traceId }.distinct().size)
    }

    @Test
    fun `tracks dispute votes finalization and report consumption`() {
        val indexer = RosenIndexer(manifest)
        indexer.apply(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis())))
        indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
        indexer.registerActionGenesis(actionBox("report", "reportScript", "report0"), "report")
        indexer.registerActionGenesis(actionBox("open", "openScript", "open0"), "open")
        indexer.registerActionGenesis(actionBox("merge", "mergeScript", "merge0"), "merge")
        repeat(8) { index -> indexer.apply(admitTransaction(indexer, index)) }
        indexer.apply(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), listOf(vaultGenesis())))
        indexer.apply(commitTransaction(indexer))
        val committed = indexer.deals.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.openDispute(indexer, committed, funding(), 0, ByteArray(33) { 1 }, byteArrayOf(1), 0, "openTx", 141)))
        assertEquals(1, indexer.disputes.size)
        val digest = ByteArray(32) { 9 }
        repeat(5) { index ->
            val dispute = indexer.disputes.values.single().box
            val permit = indexer.pools.getValue(poolId).permits.getValue(index)
            assertTrue(indexer.apply(RosenTransactionFactory.vote(indexer, dispute, permit, digest, "vote$index", 142 + index)))
        }
        val voted = indexer.disputes.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.finalizeDispute(indexer, voted, digest, "finalize", 150)))
        val finalized = indexer.disputes.values.single().box
        assertEquals(1, finalized.longs(6)[3])
        val deal = indexer.deals.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.sourceDisputeReport(indexer, deal, finalized, funding(), "disputeReport", 151)))
        assertEquals(0, indexer.disputes.size)
        assertEquals(1, indexer.deals.values.single().box.longs(7)[3])
        assertEquals(100_000_000, indexer.pools.getValue(poolId).box.token(1).amount)

        val reportedDeal = indexer.deals.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.openDispute(indexer, reportedDeal, funding(), 1, indexer.pools.getValue(poolId).box.tree(5), byteArrayOf(1), 1, "openDestination", 151)))
        repeat(5) { index ->
            val dispute = indexer.disputes.values.single().box
            val permit = indexer.pools.getValue(poolId).permits.getValue(index)
            assertTrue(indexer.apply(RosenTransactionFactory.vote(indexer, dispute, permit, digest, "destinationVote$index", 152 + index)))
        }
        val destinationVoted = indexer.disputes.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.finalizeDispute(indexer, destinationVoted, digest, "finalizeDestination", 160)))
        val destinationFinal = indexer.disputes.values.single().box
        val dealBeforeMerge = indexer.deals.values.single().box
        assertTrue(indexer.apply(RosenTransactionFactory.serviceMergeDispute(indexer, dealBeforeMerge, destinationFinal, funding(), "mergeDestination", 161)))
        assertEquals(0, indexer.deals.size)
        assertEquals(0, indexer.disputes.size)
        assertEquals(0, indexer.vaults.getValue(vaultId).box.longs(8)[0])
    }

    @Test
    fun `tracks withdrawal announcement completion and snapshot recovery`() {
        val indexer = RosenIndexer(manifest)
        indexer.apply(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis())))
        indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
        repeat(8) { index -> indexer.apply(admitTransaction(indexer, index)) }

        assertTrue(indexer.apply(ChainTransaction("vaultGenesis", 21, listOf(funding()), emptyList(), listOf(vaultGenesis()))))
        val genesisSnapshot = indexer.snapshot()

        val announcement = RosenTransactionFactory.announceWithdrawal(indexer, vaultId, "announce", 30)
        val malformed = announcement.copy(outputs = listOf(announcement.outputs[0].copy(value = announcement.outputs[0].value - 1)))
        assertFalse(indexer.apply(malformed))
        assertNull(indexer.vaults[vaultId])
        indexer.restore(genesisSnapshot)
        assertTrue(indexer.apply(announcement))
        assertEquals(30L, indexer.vaults.getValue(vaultId).box.long(7))

        val announcedSnapshot = indexer.snapshot()
        val vault = indexer.vaults.getValue(vaultId).box
        val recipient = RosenBox("withdraw:0", "other", vault.value, 5071, vault.tokens, emptyMap())
        val completion = RosenTransactionFactory.completeWithdrawal(indexer, vaultId, listOf(recipient), "withdraw", 5071)
        assertTrue(indexer.apply(completion))
        assertNull(indexer.vaults[vaultId])
        indexer.restore(announcedSnapshot)
        assertEquals(vault, indexer.vaults.getValue(vaultId).box)
    }

    @Test
    fun `ignores stray boxes at the vault address`() {
        val indexer = RosenIndexer(manifest)
        indexer.apply(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis())))
        indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
        repeat(8) { index -> indexer.apply(admitTransaction(indexer, index)) }
        val vault = vaultGenesis()
        val others = listOf(
            vault.copy(id = "payment", tokens = emptyList(), registers = emptyMap()),
            vault.copy(id = "twoTokens", tokens = vault.tokens.take(2)),
            vault.copy(id = "noRegisters", registers = emptyMap()),
            vault.copy(id = "ownerAsBytes", registers = vault.registers + (4 to BytesValue(RosenSchnorr.publicKey(owner)))),
            vault.copy(id = "announcementAsList", registers = vault.registers + (7 to LongsValue(listOf(0)))),
        )

        others.forEach { assertFalse(indexer.apply(ChainTransaction(it.id, 20, listOf(funding()), emptyList(), listOf(it))), it.id) }
        assertTrue(indexer.vaults.isEmpty())
        assertTrue(indexer.apply(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), others + vault)))
        assertEquals(vault, indexer.vaults.getValue(vaultId).box)
    }

    @Test
    fun `rejects directly formed pool and ends unrecognized vault lineage`() {
        val malformed = poolGenesis().copy(registers = poolGenesis().registers + (6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000))))
        val indexer = RosenIndexer(manifest)
        assertFalse(indexer.apply(ChainTransaction("bad", 1, listOf(funding()), emptyList(), listOf(malformed))))
        assertNull(indexer.pools[poolId])
        assertTrue(indexer.apply(ChainTransaction("genesis", 2, listOf(funding()), emptyList(), listOf(poolGenesis()))))
        repeat(8) { index ->
            if (index == 0) indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
            indexer.apply(admitTransaction(indexer, index))
        }
        indexer.apply(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), listOf(vaultGenesis())))
        val badCommit = commitTransaction(indexer).let { tx ->
            tx.copy(context = tx.context + (0 to (tx.context.getValue(0) + (2 to ByteArray(65)))))
        }
        assertFalse(indexer.apply(badCommit))
        assertNull(indexer.vaults[vaultId])
    }

    @Test
    fun `indexes a source report whose deal output keeps an earlier creation height`() {
        val indexer = RosenIndexer(manifest)
        indexer.apply(ChainTransaction("genesis", 1, listOf(funding()), emptyList(), listOf(poolGenesis())))
        indexer.registerActionGenesis(actionBox("admit", "admitScript", "admit0"), "admit")
        indexer.registerActionGenesis(actionBox("report", "reportScript", "report0"), "report")
        repeat(8) { index -> indexer.apply(admitTransaction(indexer, index)) }
        indexer.apply(ChainTransaction("vaultGenesis", 20, listOf(funding()), emptyList(), listOf(vaultGenesis())))
        indexer.apply(commitTransaction(indexer))
        val deal = indexer.deals.values.single().box

        // The source_report contract bounds the report height against the chain height, not against the
        // deal output's creation height. An operator may carry the deal's original creation height onto
        // the report output, which is a legal box in a block at the report height. The indexer must index
        // such a report instead of failing to recognize it and dropping the live deal as a spent input.
        val report = reportTransaction(indexer, deal)
        val mutated = report.copy(
            outputs = report.outputs.map {
                if (it.scriptHash == manifest.dealScriptHash) it.copy(creationHeight = deal.creationHeight) else it
            },
        )

        assertTrue(indexer.apply(mutated))
        assertEquals(1, indexer.deals.values.single().box.longs(7)[3])
    }

    private fun poolGenesis(): RosenBox = RosenBox(
        "pool0", "pool", 2_000_000, 1,
        listOf(RosenToken(poolId, 1), RosenToken("ab".repeat(32), 100_000_000), RosenToken("cd".repeat(32), 8)),
        mapOf(
            4 to BytesListValue(List(8) { ByteArray(0) }), 5 to TreeValue(ByteArray(33)),
            6 to LongsValue(listOf(0, 5, 180, 50_000, 500_000_000)), 7 to BytesValue(ByteArray(32) { 11 }),
            8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
            9 to BytesListValue(listOf("cd".repeat(32).hexToBytes(), "ab".repeat(32).hexToBytes())),
        ),
    )

    private fun admitTransaction(indexer: RosenIndexer, index: Int): ChainTransaction {
        val pool = indexer.pools.getValue(poolId)
        val action = indexer.actions.values.single { it.token(0).id == "admit" }
        val key = RosenSchnorr.publicKey(operators[index])
        val keys = pool.box.byteLists(4).mapIndexed { i, old -> if (i == index) key else old }
        val output = pool.box.copy(
            id = "pool${index + 1}", creationHeight = index + 2,
            tokens = pool.box.tokens.take(2) +
                if (index < 7) listOf(pool.box.tokens[2].copy(amount = 7L - index)) else emptyList(),
            registers = pool.box.registers + (4 to BytesListValue(keys)) + (6 to LongsValue(pool.box.longs(6).mapIndexed { i, v -> if (i == 0) index + 1L else v })),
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

    private fun vaultGenesis() = RosenBox(
        "vault0", "vault", 20_000_000, 20,
        listOf(RosenToken(vaultId, 1), RosenToken(collateralId, 1_000_000), RosenToken(dealTokenId, 100)),
        mapOf(
            4 to GroupValue(RosenSchnorr.publicKey(owner)), 5 to TreeValue(ByteArray(33)), 6 to LongValue(-1),
            7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
        ),
    )

    private fun terms() = RosenDealTerms(
        vaultId = vaultId.hexToBytes(), nonce = 0, sourceChain = 1, sourceAsset = ByteArray(32) { 21 },
        sourceAddress = ByteArray(32) { 1 }, serviceDepositAddress = ByteArray(32) { 2 }, backupRecipientHash = ByteArray(32) { 7 },
        sourceAmount = 100_000, destinationChain = 2, destinationAsset = ByteArray(32) { 22 }, receivingAddress = ByteArray(32) { 3 },
        minimumReceiveAmount = 95_000, signedAt = 100, sourcePoolId = poolId.hexToBytes(), destinationPoolId = poolId.hexToBytes(),
        payoutAmount = 10_000, maxDisputeNanoErg = 2_000_000,
    )

    private fun commitTransaction(indexer: RosenIndexer): ChainTransaction {
        val terms = terms()
        val encoded = terms.encode()
        val request = PreDealRequest(encoded, RosenSchnorr.sign(owner, RosenProtocol.serviceMessage(encoded)), 1000)
        val events = operators.mapIndexed { index, secret ->
            val result = AttestationOperator(indexer, InMemorySafetyStore(), poolId.hexToBytes(), index, secret, traceSink).attest(request, 100)
            val stamp = (result as OperatorResult.Accepted).value
            p2pgate.rosen.offchain.nostr.StampEvents.preDeal(secret, 100, stamp, p2pgate.dealprotocol.Blake2b256.digest(terms.dealId).toHex())
        }
        val quorum = p2pgate.rosen.offchain.nostr.StampEvents.collectPreDeal(
            events, manifest.deploymentId, poolId.hexToBytes(), vaultId.hexToBytes(), 0, terms.dealId,
            operators.map(RosenSchnorr::publicKey), 100,
        )!!
        return RosenTransactionFactory.commit(indexer, terms, request.serviceSignature, quorum, ByteArray(33) { 1 }, byteArrayOf(1), "commit", 21, traceSink)
    }

    private fun reportTransaction(indexer: RosenIndexer, deal: RosenBox): ChainTransaction {
        val digest = ByteArray(32) { 9 }
        val height = 1021L
        val events = operators.mapIndexed { index, secret ->
            val request = PaymentRequest(deal.bytes(4), 0, digest, height, height, 1100, "ab".repeat(32), 2000)
            val result = PaymentOperator(indexer, InMemorySafetyStore(), poolId.hexToBytes(), index, secret, traceSink).attest(request)
            val stamp = (result as OperatorResult.Accepted).value
            p2pgate.rosen.offchain.nostr.StampEvents.payment(secret, 1100, stamp, p2pgate.dealprotocol.Blake2b256.digest(deal.bytes(4)).toHex())
        }
        val quorum = p2pgate.rosen.offchain.nostr.StampEvents.collectPayment(
            events, manifest.deploymentId, poolId.hexToBytes(), deal.bytes(4), 0, digest, height, operators.map(RosenSchnorr::publicKey),
        )!!
        return RosenTransactionFactory.sourceReport(indexer, deal, funding(), digest, height, quorum, "sourceReport", 1021, traceSink)
    }

    private fun mergeTransaction(indexer: RosenIndexer, deal: RosenBox): ChainTransaction {
        val digest = ByteArray(32) { 10 }
        val height = 1220L
        val events = operators.mapIndexed { index, secret ->
            val request = PaymentRequest(deal.bytes(4), 1, digest, height, height, 1220, "cd".repeat(32), 2000)
            val result = PaymentOperator(indexer, InMemorySafetyStore(), poolId.hexToBytes(), index, secret, traceSink).attest(request)
            val stamp = (result as OperatorResult.Accepted).value
            p2pgate.rosen.offchain.nostr.StampEvents.payment(secret, 1220, stamp, p2pgate.dealprotocol.Blake2b256.digest(deal.bytes(4)).toHex())
        }
        val quorum = p2pgate.rosen.offchain.nostr.StampEvents.collectPayment(
            events, manifest.deploymentId, poolId.hexToBytes(), deal.bytes(4), 1, digest, height, operators.map(RosenSchnorr::publicKey),
        )!!
        return RosenTransactionFactory.serviceMerge(indexer, deal, funding(), digest, height, quorum, "serviceMerge", 1220, traceSink)
    }

    private fun actionBox(nft: String, script: String, id: String) = RosenBox(id, script, 1_000_000, 1, listOf(RosenToken(nft, 1)), emptyMap())
    private fun funding() = RosenBox("funding", "other", 1_000_000_000, 1, emptyList(), emptyMap())
}
