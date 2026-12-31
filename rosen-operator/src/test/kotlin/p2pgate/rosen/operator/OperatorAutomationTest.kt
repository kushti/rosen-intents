package p2pgate.rosen.operator

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import java.math.BigInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.EvidenceWatch
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.InMemoryEvidenceWatchStore
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.DissolveStamp
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger

@OptIn(ExperimentalCoroutinesApi::class)
class OperatorAutomationTest {
    @Test
    fun `a vote waits for its block without errors`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.unavailable = "/transactions/unconfirmed"
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())
        assertEquals(emptyList(), operator.errors())

        operator.unavailable = "/info"
        operator.mempool.clear()
        operator.block(1002)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())

        operator.unavailable = null
        operator.block(1003, transaction = operator.lastTransaction(), votes = 1)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a vote is repeated when another vote spends the dispute first`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.mempool.clear()
        operator.block(1001, disputeId = "dispute-2")
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals("dispute-2", operator.lastTransaction().inputs.first().id)
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a finalization is repeated for the next block`() = runTest {
        val operator = Operator(this)
        operator.block(1090)
        operator.mempool.clear()
        operator.block(1091)
        assertEquals(
            listOf(OperatorActionType.FINALIZE_DISPUTE to OutboxState.BROADCAST, OperatorActionType.FINALIZE_DISPUTE to OutboxState.FAILED),
            operator.actions(),
        )
        assertEquals(1092, operator.lastTransaction().height)
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a refused vote is tried again only in the next block`() = runTest {
        val operator = Operator(this)
        operator.refusals = 1
        operator.block(1000)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals(listOf("refused by the node"), operator.errors())

        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals(listOf("refused by the node"), operator.errors())
    }

    @Test
    fun `a vote in a block that is not synchronized yet is not repeated`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.block(1001)
        operator.arrivingBlock = "block-1002"
        advanceTimeBy(10_000)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())

        operator.block(1002, transaction = operator.lastTransaction(), votes = 1)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a vote in another block of the same height is not repeated`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.block(1001)
        operator.arrivingBlock = "another-block-1001"
        advanceTimeBy(10_000)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())

        operator.reorganize(1001..1002, operator.lastTransaction())
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a reorganization does not repeat a vote in the mempool or in the new chain`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.reorganize(1000..1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())

        operator.mempool.clear()
        operator.reorganize(1000..1002, operator.lastTransaction())
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a vote that a reorganization drops is repeated`() = runTest {
        val operator = Operator(this)
        operator.block(1000)
        operator.mempool.clear()
        operator.reorganize(1000..1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.REORGED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup fails a lost signed vote before accepting new actions and lets the next block vote`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "crashed-vote-1000")

        operator.initialize()
        assertEquals(OutboxState.FAILED, operator.actionState(stuck.id))
        assertEquals(emptySet(), operator.conflictingInputs(stuck))
        assertEquals("""{"id":"crashed-vote-1000"}""", operator.signedJsonForRetry(stuck.id))

        operator.start()
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup cancels an approved vote and allows a vote at the next tested height`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedApprovedVote(stateVersion = 999, txId = "unsigned-vote-999")

        operator.initialize()
        assertEquals(OutboxState.CANCELLED, operator.actionState(stuck.id))
        assertEquals(emptySet(), operator.conflictingInputs(stuck))

        operator.start()
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.CANCELLED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `a prepared vote survives startup and is cancelled once it has expired`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedPreparedVote(stateVersion = 999, txId = "unapproved-vote-999")

        operator.initialize()
        operator.start()
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.PREPARED), operator.actions())

        operator.expirePrepared()
        operator.block(1002)
        assertEquals(OutboxState.CANCELLED, operator.actionState(stuck.id))
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.CANCELLED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup promotes a signed vote in the mempool to broadcast without duplicating it`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "mempool-vote-1000")
        operator.mempool += "mempool-vote-1000"

        operator.initialize()
        assertEquals(OutboxState.BROADCAST, operator.actionState(stuck.id))
        assertTrue(operator.conflictingInputs(stuck).isNotEmpty())

        operator.start()
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST), operator.actions())

        operator.mempool.clear()
        operator.block(1002, transaction = stuck.transaction, votes = 1)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup confirms a signed vote already in the synchronized chain`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "confirmed-vote-1000")
        operator.stageChainBlock(1001, transaction = stuck.transaction)

        operator.initialize()
        assertEquals(OutboxState.CONFIRMED, operator.actionState(stuck.id))
        assertEquals(emptySet(), operator.conflictingInputs(stuck))

        operator.start()
        operator.block(1002, votes = 1)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup keeps an inconclusive signed vote until the arriving block is synchronized`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "arriving-vote-1000")
        operator.arrivingBlock = "block-1001"

        operator.initialize()
        assertEquals(OutboxState.SIGNED, operator.actionState(stuck.id))
        assertTrue(operator.conflictingInputs(stuck).isNotEmpty())

        operator.start()
        operator.block(1001, transaction = stuck.transaction, votes = 1)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.CONFIRMED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup keeps a signed vote while mempool lookup fails and recovers once the node responds`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "unavailable-vote-1000")
        operator.unavailable = "/transactions/unconfirmed"

        operator.initialize()
        assertEquals(OutboxState.SIGNED, operator.actionState(stuck.id))

        operator.start()
        operator.block(1001)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.SIGNED), operator.actions())

        operator.unavailable = null
        operator.block(1002)
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `chain loop does not fail a new signed action created after startup`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        operator.pauseAutomation()
        operator.initialize()
        operator.start()

        val inFlight = operator.seedSignedAction(
            type = OperatorActionType.OPEN_DISPUTE,
            stateVersion = 1000,
            txId = "in-flight-open-1000",
            inputs = listOf("deal-box", "funding-in-flight"),
        )
        operator.block(1001)
        operator.block(1002)
        assertEquals(OutboxState.SIGNED, operator.actionState(inFlight.id))
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup reconciles a signed dissolution on a dissolved pool`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val dissolve = operator.seedSignedAction(
            type = OperatorActionType.DISSOLVE_POOL,
            stateVersion = 1000,
            txId = "dissolve-1000",
            inputs = listOf("pool-tracker", "funding-dissolve"),
        )
        operator.recordBlock(1001, transaction = dissolve.transaction, dissolved = true)

        operator.initialize()
        assertTrue(operator.isPoolDissolved())
        assertEquals(OutboxState.CONFIRMED, operator.actionState(dissolve.id))
        assertEquals(emptySet(), operator.conflictingInputs(dissolve))
    }

    @Test
    fun `starting without initialize still recovers a pre-existing signed vote before automating`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "start-only-vote-1000")

        operator.start()
        operator.block(1001)
        assertEquals(OutboxState.FAILED, operator.actionState(stuck.id))
        assertEquals(listOf(OperatorActionType.VOTE to OutboxState.BROADCAST, OperatorActionType.VOTE to OutboxState.FAILED), operator.actions())
        assertEquals(emptyList(), operator.errors())
    }

    @Test
    fun `startup reconciles a signed vote older than the newest 1000 rows`() = runTest {
        val operator = Operator(this, startImmediately = false)
        operator.recordBlock(1000)
        val stuck = operator.seedSignedVote(stateVersion = 1000, txId = "paged-vote-1000")
        operator.seedCancelledActions(count = 1005, stateVersion = 1000)

        operator.initialize()
        assertEquals(OutboxState.FAILED, operator.actionState(stuck.id))
        assertEquals(emptySet(), operator.conflictingInputs(stuck))
    }

    /** An operator with one dispute, voting deadline at height 1080. */
    private class Operator(private val scope: TestScope, startImmediately: Boolean = true) {
        val mempool = mutableSetOf<String>()
        var refusals = 0
        /** Requests that start with this path fail. */
        var unavailable: String? = null
        /** The node receives this block, with all waiting transactions, when it is asked for its mempool. */
        var arrivingBlock: String? = null
        private var lastBlock: String? = null
        private val fork = mutableMapOf<Int, ChainBlock>()
        private val poolId = "01".repeat(32)
        private val dealId = "05".repeat(32)
        private val operatorKey = ByteArray(33) { 7 }
        private val store = InMemoryOperatorStore()
        private val runtime = OperatorRuntimeState("04".repeat(32), poolId, 0, setOf(OperatorRole.ATTESTATION), readOnly = false, relaysRequired = 0)
        private val indexer = RosenIndexer(operatorTestManifest())
        private val outbox = ActionOutbox(store, approvalExpirySeconds = 60, clockSeconds = { ++clock })
        private var clock = 1000L
        private var built = 0
        private val daemon: OperatorDaemon

        private val transactions = object : ControlTransactionFactory {
            override suspend fun openDispute(dealId: String, reportKind: Int, stateVersion: Int) = error("not automatic")
            override suspend fun vote(dealId: String, reportKind: Int, eventDigest: ByteArray, stateVersion: Int) = spend(stateVersion, "permit")
            override suspend fun finalizeDispute(dealId: String, reportKind: Int, paidDigest: ByteArray?, stateVersion: Int) = spend(stateVersion)
            override suspend fun dissolveStamp(stateVersion: Int) = error("not automatic")
            override suspend fun dissolvePool(stamps: List<DissolveStamp>, stateVersion: Int) = error("not automatic")

            private fun spend(stateVersion: Int, vararg others: String) = operatorEmptyTransaction(stateVersion + 1, "transaction-${built++}").let { tx ->
                tx.copy(inputs = listOf(indexer.disputes.values.single().box) + others.map { tx.inputs.single().copy(id = it) } + tx.inputs)
            }
        }
        private val executor = object : TransactionExecutor {
            override suspend fun execute(action: ActionRecord): ActionRecord {
                outbox.markSigned(action.id, "00", "{}", action.transaction.id)
                if (refusals-- > 0) {
                    outbox.markFailed(action.id, "refused by the node")
                    error("refused by the node")
                }
                mempool += action.transaction.id
                return outbox.markBroadcast(action.id, action.transaction.id)
            }
            override suspend fun retry(actionId: String) = error("not automatic")
        }

        init {
            val chain = object : ErgoChainGateway {
                override suspend fun fullHeight() = maxOf(fork.keys.maxOrNull() ?: -1, store.cursorHeight())
                override suspend fun headerIdAt(height: Int) = fork[height]?.id ?: store.blockIdAt(height)!!
                override suspend fun blockAt(height: Int) = fork.getValue(height)
            }
            val node = RosenErgoNode("http://node", HttpClient(MockEngine) {
                engine {
                    dispatcher = UnconfinedTestDispatcher(scope.testScheduler)
                    addHandler { request ->
                        val path = request.url.encodedPath
                        if (unavailable?.let(path::startsWith) == true) return@addHandler respond("{}", HttpStatusCode.ServiceUnavailable)
                        if (path == "/info") return@addHandler respond("""{"bestFullHeaderId":"${lastBlock ?: store.cursorHeaderId()}"}""")
                        if (arrivingBlock != null) {
                            lastBlock = arrivingBlock
                            arrivingBlock = null
                            mempool.clear()
                        }
                        val found = path.startsWith("/transactions/unconfirmed/byTransactionId/") && path.substringAfterLast('/') in mempool
                        respond("{}", if (found) HttpStatusCode.OK else HttpStatusCode.NotFound)
                    }
                }
            })
            val watches = InMemoryEvidenceWatchStore()
            watches.register(EvidenceWatch(
                "monero", dealId, ByteArray(0), "address", ByteArray(32), ByteArray(32), 0, 1uL, Long.MAX_VALUE, 10,
                status = EvidenceWatchStatus.SIGNED, eventDigest = "09".repeat(32),
            ))
            val gateway = NostrGateway(emptyList(), worker = { _, _ -> })
            val nostr = OperatorNostrWorker(
                emptyList(), gateway, PrivateNostrMessenger(gateway, BigInteger.ONE), BigInteger.ONE, store, runtime, indexer, null, null,
            )
            record(999, null, "dispute-1", 0)
            daemon = OperatorDaemon(
                OperatorConfig.fromEnv(OperatorConfigTest().requiredEnv() + ("ROSEN_ROLES" to "attestation")), indexer, store, runtime,
                ChainSynchronizer(indexer, store, chain, 1, 100), node, nostr, watches, null, transactions, outbox, executor, operatorKey,
            )
            if (startImmediately) daemon.start(scope.backgroundScope)
        }

        suspend fun initialize() {
            lastBlock = null
            daemon.initialize()
        }

        fun start() {
            daemon.start(scope.backgroundScope)
        }

        fun pauseAutomation() = store.setAutomationPaused(true)
        fun isPoolDissolved() = runtime.poolDissolved
        fun actionState(id: String) = store.findAction(id)?.state
        fun conflictingInputs(action: ActionRecord) = store.conflictingActiveInputs(action.transaction.inputs.map { it.id }.toSet())
        fun signedJsonForRetry(id: String) = outbox.signedJsonForRetry(id)

        fun seedSignedVote(stateVersion: Int, txId: String, disputeId: String = "dispute-1"): ActionRecord =
            outbox.markSigned(seedApprovedVote(stateVersion, txId, disputeId).id, "00", """{"id":"$txId"}""", txId)

        fun seedApprovedVote(stateVersion: Int, txId: String, disputeId: String = "dispute-1"): ActionRecord =
            seedPreparedVote(stateVersion, txId, disputeId).let { outbox.approve(it.id, it.requestHash, stateVersion) }

        fun seedPreparedVote(stateVersion: Int, txId: String, disputeId: String = "dispute-1"): ActionRecord {
            val base = operatorEmptyTransaction(stateVersion + 1, txId)
            val tx = base.copy(inputs = listOf(disputeBox(disputeId, 0), base.inputs.single().copy(id = "permit"), base.inputs.single()))
            return outbox.prepare(OperatorActionType.VOTE, tx, stateVersion, "auto:vote:$disputeId:${"09".repeat(32)}:$stateVersion")
        }

        fun expirePrepared() { clock += 60 }

        fun seedSignedAction(
            type: OperatorActionType,
            stateVersion: Int,
            txId: String,
            inputs: List<String>,
            idempotencyKey: String? = null,
        ): ActionRecord {
            val base = operatorEmptyTransaction(stateVersion + 1, txId)
            val tx = base.copy(inputs = inputs.map { base.inputs.single().copy(id = it) })
            val prepared = outbox.prepare(type, tx, stateVersion, idempotencyKey)
            outbox.approve(prepared.id, prepared.requestHash, stateVersion)
            return outbox.markSigned(prepared.id, "00", """{"id":"$txId"}""", txId)
        }

        fun seedCancelledActions(count: Int, stateVersion: Int) {
            repeat(count) { index ->
                val tx = operatorEmptyTransaction(stateVersion + 1, "cancelled-$index")
                val prepared = outbox.prepare(OperatorActionType.OPEN_DISPUTE, tx, stateVersion)
                outbox.cancel(prepared.id, prepared.requestHash)
            }
        }

        fun recordBlock(height: Int, transaction: ChainTransaction? = null, disputeId: String = "dispute-1", votes: Int = 0, dissolved: Boolean = false) {
            record(height, transaction, disputeId, votes, dissolved)
        }

        fun stageChainBlock(height: Int, transaction: ChainTransaction? = null) {
            fork[height] = ChainBlock("block-$height", "block-${height - 1}", height, listOfNotNull(transaction?.copy(height = height)))
        }

        /** Adds a block and lets the operator work until shortly before the next one. */
        fun block(height: Int, transaction: ChainTransaction? = null, disputeId: String = "dispute-1", votes: Int = 0) {
            lastBlock = null
            record(height, transaction, disputeId, votes)
            scope.advanceTimeBy(60_000)
        }

        /** Replaces the last blocks. The first new block contains the transaction. */
        fun reorganize(heights: IntRange, transaction: ChainTransaction? = null) {
            val chain = "fork-${heights.last}"
            lastBlock = null
            heights.forEach { height ->
                val parent = if (height == heights.first) "block-${height - 1}" else "$chain-${height - 1}"
                fork[height] = ChainBlock("$chain-$height", parent, height, if (height == heights.first) listOfNotNull(transaction?.copy(height = height)) else emptyList())
            }
            scope.advanceTimeBy(60_000)
        }

        fun actions() = store.listActions(10, 0).sortedByDescending { it.stateVersion }.map { it.type to it.state }
        fun lastTransaction() = store.listActions(10, 0).maxBy { it.stateVersion }.transaction
        fun errors() = store.recentAudit(100).map { it.result }

        private fun disputeBox(disputeId: String, votes: Int) = RosenBox(
            disputeId, "dispute", 1_000_000, 900, listOf(RosenToken("02".repeat(32), 1)),
            mapOf(
                6 to LongsValue(listOf(900, 1080, 0, 0, 0)), 7 to BytesListValue(listOf(poolId.hexToBytes(), dealId.hexToBytes())),
                8 to BytesListValue(List(8) { if (it < votes) ByteArray(32) { 9 } else ByteArray(0) }),
            ),
        )

        private fun record(height: Int, transaction: ChainTransaction?, disputeId: String, votes: Int, dissolved: Boolean = false) {
            val pool = RosenBox(
                "pool-tracker", "pool", 1_000_000, 900, listOf(RosenToken(poolId, 1)),
                mapOf(4 to BytesListValue(List(8) { operatorKey }), 6 to LongsValue(listOf(8L))),
            )
            val dispute = disputeBox(disputeId, votes)
            store.recordBlock(
                ChainBlock("block-$height", "block-${height - 1}", height, listOfNotNull(transaction)),
                RosenIndexerSnapshot(
                    pools = if (dissolved) emptyMap() else mapOf(poolId to TrackedPool(pool)),
                    vaults = emptyMap(),
                    deals = emptyMap(),
                    disputes = mapOf(dispute.id to TrackedDispute(dispute)),
                    actions = emptyMap(),
                    lastHeight = height,
                    dissolvedPools = if (dissolved) setOf(poolId) else emptySet(),
                ),
            )
        }
    }
}
