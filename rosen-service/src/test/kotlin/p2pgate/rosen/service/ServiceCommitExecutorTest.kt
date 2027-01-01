package p2pgate.rosen.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.math.BigInteger
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.offchain.*
import p2pgate.rosen.operator.liveManifest
import sigmastate.crypto.DLogProtocol

class ServiceCommitExecutorTest {
    @Test fun `direct swap succeeds with current source and destination evidence`() = runLifecycle(LifecycleOutcome.DIRECT)
    @Test fun `direct swap uses the selected vault when multiple vaults are active`() = runLifecycle(LifecycleOutcome.DIRECT, serviceSecondVault)
    @Test fun `paid destination dispute settles in dispute form`() = runLifecycle(LifecycleOutcome.DESTINATION_PAID_DISPUTE)
    @Test fun `paid source dispute advances to user paid and settles`() = runLifecycle(LifecycleOutcome.SOURCE_PAID_DISPUTE)
    @Test fun `source nonpayment finalizes and refunds after timeout`() = runLifecycle(LifecycleOutcome.SOURCE_NONPAYMENT)
    @Test fun `destination nonpayment finalizes and pays user after deadline`() = runLifecycle(LifecycleOutcome.DESTINATION_NONPAYMENT)
    @Test fun `direct swap succeeds with Firo terms and event digests`() = runLifecycle(LifecycleOutcome.DIRECT, chains = LifecycleChains.FIRO)
    @Test fun `paid destination dispute settles with Firo terms and event digests`() = runLifecycle(LifecycleOutcome.DESTINATION_PAID_DISPUTE, chains = LifecycleChains.FIRO)
    @Test fun `direct swap succeeds with Parano1d terms and event digests`() = runLifecycle(LifecycleOutcome.DIRECT, chains = LifecycleChains.PARANO1D)
    @Test fun `paid destination dispute settles with Parano1d terms and event digests`() = runLifecycle(LifecycleOutcome.DESTINATION_PAID_DISPUTE, chains = LifecycleChains.PARANO1D)

    private fun runLifecycle(
        outcome: LifecycleOutcome,
        vaultId: String = serviceVault,
        chains: LifecycleChains = LifecycleChains.DEFAULT,
    ) = runTest {
        val dlog = DLogProtocol.DLogProverInput(serviceOwner)
        val fundingAddress = Address.fromSigmaBoolean(dlog.publicImage(), NetworkType.MAINNET).toString()
        val poolId = "00173ff7092f265c17d4a6dc373e501f9f167666b16fb342c2c7ec5da76a5c45"
        val disputeToken = "42d54a518c1e8f1aa8618971578224b5c6378a19dd4491fcad76afa9ec45ba4b"
        val operatorToken = "9d526aaf6aec905684079cb00c6868d50e5aec8631d664d5b067b57c9d15030c"
        val manifest = liveManifest(poolId, disputeToken, operatorToken, "ee".repeat(32), fundingAddress, listOf(
            "a727e720fce7d52dd6429db7d727de090a4bb0c3f0857c7c03c33416d5694df6",
            "0d4b5d8392f3626b88c1e25020b7776abe45a0178b5b704ae5ab3b49a44784d2",
            "4c4283962aa26ea330b6bac09b6b26ccbfa12a0c8948220719b56a4d7158a099",
            "357ee9bf0a67266524c3c353af56022003e5a725a99dbbddab8cc612262d5e07",
            "9fc987615a0deab32d0a2250c62c93dc6dd4fb02dfee5f8524aa52cfd3a54b03",
            "019a15e137f59cd3014b5442bd1a332393d408493e95f82addd36a0f2af5a776",
            "1a".repeat(32),
        ))
        val contracts = RosenRuntimeContracts(manifest, "mainnet")
        val fundingTree = SigmaBridge.p2pkTree(dlog.publicImage())
        val adapter = contracts.adapter(mapOf(
            SigmaBridge.blake2b256(fundingTree.bytes()).toHex() to fundingTree,
            ServiceTransactionSupport.minerFeeScriptHash to ServiceTransactionSupport.minerFeeTree,
        ))
        fun realBox(box: RosenBox): RosenBox = box.copy(id = adapter.box(box).id().toHex())
        val operatorKeys = (0 until 8).map { RosenSchnorr.publicKey(BigInteger.valueOf(1001L + it)) }
        val tracker = realBox(RosenBox(
            "", manifest.poolScriptHash, 10_000_000, 90,
            listOf(RosenToken(poolId, 1), RosenToken(disputeToken, 100_000_000)),
            mapOf(
                4 to BytesListValue(operatorKeys), 5 to TreeValue(SigmaBridge.avlDigest(SigmaBridge.avlEmptyInsertOnly(40, 32).tree())),
                6 to LongsValue(listOf(8, 5, 180, 50_000, 500_000_000)), 7 to BytesValue(manifest.uiRecipientHash),
                8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
                9 to BytesListValue(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes())),
            ),
            "ab".repeat(32), 0,
        ))
        val collateral = "aa".repeat(32)
        val dealToken = "cc".repeat(32)
        fun newVault(id: String, transactionId: String) = realBox(RosenBox(
            "", manifest.vaultScriptHash, 100_000_000, 90,
            listOf(RosenToken(id, 1), RosenToken(collateral, 1_000_000), RosenToken(dealToken, 100)),
            mapOf(
                4 to GroupValue(RosenSchnorr.publicKey(serviceOwner)), 5 to TreeValue(manifest.vaultEmptyTree),
                6 to LongValue(0), 7 to LongValue(0), 8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
            ),
            transactionId, 0,
        ))
        val vault = newVault(vaultId, "bc".repeat(32))
        val otherVault = if (vaultId == serviceVault) null else newVault(serviceVault, "bd".repeat(32))
        val indexer = RosenIndexer(manifest)
        indexer.pools[poolId] = TrackedPool(tracker)
        indexer.vaults[vaultId] = TrackedVault(vault)
        otherVault?.let { indexer.vaults[serviceVault] = TrackedVault(it) }
        indexer.apply(ChainTransaction("init", 100, emptyList(), emptyList(), emptyList()))
        fun recipient(chain: String, chainId: Int, field: Int, opening: ByteArray, amount: Long): ByteArray =
            if (chains.canonicalEvents) p2pgate.rosen.evidence.ChainRecipient.commitment(
                chain, chainId, field, vaultId.hexToBytes(), 1, opening, amount,
            ) else opening
        val sourceAsset = if (chains.canonicalEvents) ByteArray(32) else ByteArray(32) { 1 }
        val destinationAsset = if (chains.canonicalEvents) ByteArray(32) else ByteArray(32) { 5 }
        val terms = RosenDealTerms(
            vaultId.hexToBytes(), 1, chains.sourceChain, sourceAsset,
            recipient(chains.sourceKey, chains.sourceChain, 0, ByteArray(32) { 2 }, 1_000_000),
            recipient(chains.sourceKey, chains.sourceChain, 1, ByteArray(32) { 3 }, 1_000_000), SigmaBridge.blake2b256(fundingTree.bytes()),
            1_000_000, chains.destinationChain, destinationAsset,
            recipient(chains.destinationKey, chains.destinationChain, 2, ByteArray(32) { 6 }, 950_000), 950_000, 100,
            poolId.hexToBytes(), poolId.hexToBytes(), 100_000, 2_000_000,
        )
        val signature = RosenSchnorr.sign(serviceOwner, RosenProtocol.serviceMessage(terms.encode()))
        val store = InMemoryServiceStore()
        store.putDeal(DealRecord(
            terms.dealId.toHex(), "06".repeat(32), "07".repeat(32), "bot", terms.encode().toHex(), signature.toHex(),
            "source", "deposit", "receiving", "08".repeat(32), "09".repeat(65), 100, Long.MAX_VALUE / 2, fundingTree.bytes().toHex(),
        ))
        repeat(5) { index ->
            val secret = BigInteger.valueOf(1001L + index)
            val stamp = p2pgate.rosen.offchain.nostr.PreDealStamp(
                manifest.deploymentId.toHex(), poolId, vaultId, "1", terms.dealId.toHex(), index,
                RosenSchnorr.sign(secret, RosenProtocol.preDealMessage(poolId.hexToBytes(), terms.dealId)).toHex(), (Long.MAX_VALUE / 2).toString(),
            )
            store.recordPreDealStamp(PreDealStampRecord("1$index".padStart(64, '0'), stamp))
        }
        val vaultAvl = VaultAvlRegistry(manifest)
        val vaultGenesis = listOfNotNull(vault, otherVault).map { it.copy(registers = it.registers + (6 to LongValue(-1))) }
        vaultAvl.rebuild(listOf(ChainTransaction("genesis", 1, emptyList(), emptyList(), vaultGenesis)))
        val funding = realBox(RosenBox(
            "", SigmaBridge.blake2b256(fundingTree.bytes()).toHex(), 10_000_000, 99, emptyList(), emptyMap(), "cd".repeat(32), 0,
        ))
        var fundingSequence = 0
        fun nextFunding(): RosenBox {
            fundingSequence++
            return realBox(funding.copy(id = "", transactionId = String.format("%064x", fundingSequence), outputIndex = 0))
        }
        var submitted = ""
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath != "/transactions") return@MockEngine respond("missing", HttpStatusCode.NotFound)
            submitted = (request.body as io.ktor.http.content.OutgoingContent.ByteArrayContent).bytes().decodeToString()
            val id = Regex("\\\"id\\\":\\\"([0-9a-f]{64})\\\"").find(submitted)?.groupValues?.get(1)
                ?: return@MockEngine respond("missing id", HttpStatusCode.BadRequest)
            respond("\"$id\"", headers = headersOf("Content-Type", listOf(ContentType.Application.Json.toString())))
        })
        val node = RosenErgoNode("http://node", client)
        try {
            val executor = AppkitServiceTransactionExecutor(store, contracts, "mainnet", fundingTree, node, serviceOwner, indexer)
            val watchStore = InMemoryEvidenceWatchStore()
            val evidenceConnectors = listOf(
                CurrentEvidenceConnector(chains.sourceKey, chains.sourceChain),
                CurrentEvidenceConnector(chains.destinationKey, chains.destinationChain),
            ).distinctBy { it.chainKey to it.wireChainId }
            val evidence = EvidenceCoordinator(evidenceConnectors, watchStore, manifest.disputeMinNanoErg)
            val poolAvl = PoolAvlRegistry(manifest)
            poolAvl.rebuild(listOf(ChainTransaction("pool-genesis", 1, emptyList(), emptyList(), listOf(tracker.copy(
                tokens = listOf(tracker.tokens[0], tracker.tokens[1], RosenToken(operatorToken, 8)),
                registers = tracker.registers + (4 to BytesListValue(List(8) { ByteArray(0) })) + (6 to LongsValue(listOf(0, 5, 180, 50_000, 500_000_000))),
            )))))
            val planner = ServiceActionPlanner(
                store, indexer, poolAvl, vaultAvl, { _, _ -> nextFunding() }, executor, evidence,
                clockSeconds = { 100 },
            )
            val action = assertNotNull(planner.commitReady(terms.dealId.toHex()))
            assertEquals(ServiceOutboxState.BROADCAST, action.state, action.error)
            assertNotNull(action.signedJson)
            assertNotNull(action.broadcastId)
            assertTrue(action.transaction.outputs.any { it.scriptHash == ServiceTransactionSupport.minerFeeScriptHash && it.value == 1_000_000L })
            assertTrue(action.transaction.outputs.any { it.scriptHash == funding.scriptHash && it.value == 9_000_000L })
            assertTrue(submitted.contains(action.broadcastId!!))
            assertEquals(1, action.transaction.dataInputs.size)

            suspend fun confirm(action: ServiceActionRecord): ChainTransaction {
                val canonical = action.transaction.copy(
                    id = action.broadcastId!!,
                    outputs = action.transaction.outputs.mapIndexed { index, output ->
                        realBox(output.copy(transactionId = action.broadcastId, outputIndex = index))
                    },
                )
                assertTrue(indexer.apply(canonical))
                poolAvl.apply(canonical)
                vaultAvl.apply(canonical)
                store.recordBlock(ChainBlock(canonical.id, "parent-${canonical.height}", canonical.height, listOf(canonical)), indexer.snapshot())
                assertEquals(ServiceOutboxState.CONFIRMED, executor.reconcile(action).state)
                return canonical
            }

            fun registerAction(nft: String, sequence: Int) {
                val box = realBox(RosenBox(
                    "", manifest.actionScripts.getValue(nft), 1_000_000, 90, listOf(RosenToken(nft, 1)), emptyMap(),
                    String.format("%064x", 100 + sequence), 0,
                ))
                indexer.registerActionGenesis(box, nft)
            }

            fun payment(reportKind: Int, digest: String) {
                val reportHeight = indexer.snapshot().lastHeight.toLong()
                repeat(5) { index ->
                    val secret = BigInteger.valueOf(1001L + index)
                    val stamp = p2pgate.rosen.offchain.nostr.PaymentStamp(
                        manifest.deploymentId.toHex(), poolId, terms.dealId.toHex(), reportKind, digest, reportHeight.toString(), index,
                        RosenSchnorr.sign(secret, RosenProtocol.paymentMessage(poolId.hexToBytes(), terms.dealId, reportKind, digest.hexToBytes(), reportHeight)).toHex(),
                    )
                    store.recordPaymentStamp(PaymentStampRecord("9${reportKind}$index".padStart(64, '0'), stamp))
                }
                watchStore.register(p2pgate.rosen.evidence.EvidenceWatch(
                    if (reportKind == 0) chains.sourceKey else chains.destinationKey, terms.dealId.toHex(), terms.encode(), "address",
                    if (chains.canonicalEvents) {
                        if (reportKind == 0) terms.serviceDepositAddress else terms.receivingAddress
                    } else ByteArray(32) { 1 },
                    if (reportKind == 0) terms.sourceAsset else terms.destinationAsset, reportKind,
                    (if (reportKind == 0) terms.sourceAmount else terms.minimumReceiveAmount).toULong(), Long.MAX_VALUE / 2, 1,
                    status = p2pgate.rosen.evidence.EvidenceWatchStatus.SIGNED, inclusionHeight = 1, inclusionBlockHash = "block", eventDigest = digest,
                ))
            }

            confirm(action)
            val record = store.deal(terms.dealId.toHex())!!
            fun lifecycleDigest(reportKind: Int, fallback: String): String {
                if (!chains.canonicalEvents) return fallback
                val chainId = if (reportKind == 0) chains.sourceChain else chains.destinationChain
                val chainKey = if (reportKind == 0) chains.sourceKey else chains.destinationKey
                val recipientCommitment = if (reportKind == 0) terms.serviceDepositAddress else terms.receivingAddress
                val asset = if (reportKind == 0) terms.sourceAsset else terms.destinationAsset
                val amount = (if (reportKind == 0) terms.sourceAmount else terms.minimumReceiveAmount).toULong()
                val locator = p2pgate.rosen.evidence.EventLocator(
                    if (reportKind == 0) "ab".repeat(32) else "cd".repeat(32),
                    if (chainKey == "firo") 1 else 0,
                )
                return p2pgate.rosen.evidence.ChainEvent.eventId(p2pgate.rosen.evidence.ChainEvent.eventBytes(
                    chainKey, chainId, "mainnet", recipientCommitment, asset, terms.dealId, amount, locator, 1uL,
                )).toHex()
            }
            val destinationDigest = lifecycleDigest(1, "0a".repeat(32))
            val sourceDigest = lifecycleDigest(0, "09".repeat(32))

            fun advance(height: Int) {
                assertTrue(indexer.apply(ChainTransaction("time-$height", height, emptyList(), emptyList(), emptyList())) || indexer.snapshot().lastHeight == height)
            }

            fun installPermits() {
                val pool = indexer.pools.getValue(poolId)
                repeat(5) { index ->
                    val key = RosenSchnorr.publicKey(BigInteger.valueOf(1001L + index))
                    val permit = realBox(RosenBox(
                        "", manifest.permitScriptHash, manifest.permitMinNanoErg + manifest.operatorErgStake, 90,
                        listOf(RosenToken(operatorToken, 1), RosenToken(manifest.rsnTokenId, manifest.operatorRsnStake)),
                        mapOf(
                            4 to BytesValue(key), 5 to BytesValue(poolId.hexToBytes()), 6 to LongValue(index.toLong()), 7 to LongValue(90),
                        ),
                        String.format("%064x", 200 + index), 0,
                    ))
                    pool.permits[index] = permit
                }
            }

            fun vote(digest: String) {
                repeat(5) { index ->
                    val dispute = indexer.disputes.values.single().box
                    val vote = RosenTransactionFactory.vote(
                        indexer, dispute, indexer.pools.getValue(poolId).permits.getValue(index), digest.hexToBytes(),
                        "vote-$index", indexer.snapshot().lastHeight,
                    )
                    val canonical = vote.copy(outputs = vote.outputs.mapIndexed { outputIndex, output ->
                        realBox(output.copy(transactionId = vote.id, outputIndex = outputIndex))
                    })
                    assertTrue(indexer.apply(canonical))
                }
            }

            if (outcome == LifecycleOutcome.SOURCE_NONPAYMENT || outcome == LifecycleOutcome.SOURCE_PAID_DISPUTE) {
                advance(220)
                registerAction(manifest.openDisputeActionNft, 1)
                val opened = planner.request(record, DealActionBody("OPEN_DISPUTE", 0))
                assertEquals(ServiceOutboxState.BROADCAST, opened.state, opened.error)
                confirm(opened)
                if (outcome == LifecycleOutcome.SOURCE_PAID_DISPUTE) {
                    payment(0, sourceDigest)
                    installPermits()
                    vote(sourceDigest)
                } else {
                    advance(401)
                }
                val finalized = planner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = sourceDigest.takeIf { outcome == LifecycleOutcome.SOURCE_PAID_DISPUTE }))
                assertEquals(ServiceOutboxState.BROADCAST, finalized.state, finalized.error)
                confirm(finalized)
                if (outcome == LifecycleOutcome.SOURCE_PAID_DISPUTE) {
                    registerAction(manifest.sourceReportActionNft, 2)
                    val report = planner.request(record, DealActionBody("SOURCE_DISPUTE_REPORT"))
                    assertEquals(ServiceOutboxState.BROADCAST, report.state, report.error)
                    confirm(report)
                    registerAction(manifest.serviceMergeActionNft, 3)
                    payment(1, destinationDigest)
                    val merge = assertNotNull(planner.paymentReady(terms.dealId.toHex(), 1, destinationDigest, 223))
                    assertEquals(ServiceOutboxState.BROADCAST, merge.state, merge.error)
                    confirm(merge)
                } else {
                    advance(461)
                    registerAction(manifest.noDealMergeActionNft, 2)
                    val refund = planner.request(record, DealActionBody("NO_DEAL_MERGE"))
                    assertEquals(ServiceOutboxState.BROADCAST, refund.state, refund.error)
                    confirm(refund)
                }
            } else {
                registerAction(manifest.sourceReportActionNft, 1)
                payment(0, sourceDigest)
                val source = assertNotNull(planner.paymentReady(terms.dealId.toHex(), 0, sourceDigest, 101))
                assertEquals(ServiceOutboxState.BROADCAST, source.state, source.error)
                confirm(source)

                if (outcome == LifecycleOutcome.DIRECT) {
                    registerAction(manifest.serviceMergeActionNft, 2)
                    payment(1, destinationDigest)
                    val merge = assertNotNull(planner.paymentReady(terms.dealId.toHex(), 1, destinationDigest, 102))
                    assertEquals(ServiceOutboxState.BROADCAST, merge.state, merge.error)
                    confirm(merge)
                } else {
                    registerAction(manifest.openDisputeActionNft, 2)
                    val opened = planner.request(record, DealActionBody("OPEN_DISPUTE", 1))
                    assertEquals(ServiceOutboxState.BROADCAST, opened.state, opened.error)
                    if (outcome == LifecycleOutcome.DESTINATION_NONPAYMENT) {
                        // Another deal of this vault settles earlier in the same block, so the vault box that the dispute reads is no longer the newest.
                        val tracked = indexer.vaults.getValue(terms.vaultId.toHex())
                        tracked.box = realBox(tracked.box.copy(id = "", transactionId = "ee".repeat(32)))
                    }
                    confirm(opened)
                    if (outcome == LifecycleOutcome.DESTINATION_PAID_DISPUTE) {
                        payment(1, destinationDigest)
                        installPermits()
                        vote(destinationDigest)
                    } else {
                        advance(401)
                    }
                    val finalized = planner.request(record, DealActionBody("FINALIZE_DISPUTE", paidDigest = destinationDigest.takeIf { outcome == LifecycleOutcome.DESTINATION_PAID_DISPUTE }))
                    assertEquals(ServiceOutboxState.BROADCAST, finalized.state, finalized.error)
                    confirm(finalized)
                    if (outcome == LifecycleOutcome.DESTINATION_PAID_DISPUTE) {
                        registerAction(manifest.serviceMergeActionNft, 3)
                        val merge = assertNotNull(planner.paymentReady(terms.dealId.toHex(), 1, destinationDigest, 103))
                        assertEquals(ServiceOutboxState.BROADCAST, merge.state, merge.error)
                        confirm(merge)
                    } else {
                        registerAction(manifest.userPayoutActionNft, 3)
                        val payout = planner.request(record, DealActionBody("USER_PAYOUT"))
                        assertEquals(ServiceOutboxState.BROADCAST, payout.state, payout.error)
                        confirm(payout)
                    }
                }
            }
            assertTrue(indexer.trackedDeal(terms.dealId.toHex()) == null)
            otherVault?.let {
                val untouched = indexer.vaults.getValue(serviceVault).box
                assertEquals(0, untouched.long(6))
                assertEquals(it.token(1).amount, untouched.token(1).amount)
            }
            assertTrue(store.actions(terms.dealId.toHex()).count { it.state == ServiceOutboxState.CONFIRMED } >= 3)
        } finally {
            node.close()
        }
    }
}

private enum class LifecycleOutcome { DIRECT, DESTINATION_PAID_DISPUTE, SOURCE_PAID_DISPUTE, SOURCE_NONPAYMENT, DESTINATION_NONPAYMENT }

private data class LifecycleChains(
    val sourceChain: Int,
    val destinationChain: Int,
    val sourceKey: String,
    val destinationKey: String,
    val canonicalEvents: Boolean = false,
) {
    companion object {
        val DEFAULT = LifecycleChains(1, 2, "monero", "other")
        val FIRO = LifecycleChains(7, 7, "firo", "firo", canonicalEvents = true)
        val PARANO1D = LifecycleChains(8, 8, "parano1d", "parano1d", canonicalEvents = true)
    }
}

private class CurrentEvidenceConnector(
    override val chainKey: String,
    override val wireChainId: Int,
) : p2pgate.rosen.evidence.EvidenceConnector {
    override suspend fun register(request: p2pgate.rosen.evidence.WatchRequest) = p2pgate.rosen.evidence.RegisterResult.Registered(request.encodedTerms.toHex())
    override suspend fun attest(request: p2pgate.rosen.evidence.EvidenceRequest) = error("read-only test connector")
    override suspend fun collect(request: p2pgate.rosen.evidence.EvidenceRequest) = error("read-only test connector")
    override suspend fun isCurrent(stamp: p2pgate.rosen.offchain.nostr.PaymentStamp): Boolean = true
    override suspend fun checkReorgs() = Unit
    override suspend fun health() = p2pgate.rosen.evidence.ConnectorHealth(mapOf(chainKey to true))
}
