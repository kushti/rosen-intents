package p2pgate.rosen.operator

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.content.TextContent
import java.math.BigInteger
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.ergoplatform.ErgoBox
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.wallet.serialization.JsonCodecsWrapper
import p2pgate.contracts.SigmaBridge
import p2pgate.contracts.TestPreHeader
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.DissolveStamp
import scala.jdk.javaapi.CollectionConverters
import sigmastate.crypto.DLogProtocol

/** Runs every operator action against the compiled contracts and the transaction rules of the node. */
class AppkitTransactionExecutorTest {
    @Test
    fun `disputes are opened in their first and last block`() = runTest {
        ActionEnvironment(lastHeight = 1019, dealStatus = 0).execute(OperatorActionType.OPEN_DISPUTE) { openDispute(dealId, 0, it) }
        ActionEnvironment(lastHeight = 1259, dealStatus = 0).execute(OperatorActionType.OPEN_DISPUTE) { openDispute(dealId, 0, it) }
        ActionEnvironment(lastHeight = 1999, dealStatus = 1).execute(OperatorActionType.OPEN_DISPUTE) { openDispute(dealId, 1, it) }
    }

    @Test
    fun `vote is accepted until the voting deadline`() = runTest {
        ActionEnvironment(lastHeight = 1079, votes = 4).execute(OperatorActionType.VOTE) { vote(dealId, 0, digest, it) }
        assertFailsWith<IllegalArgumentException> { ActionEnvironment(lastHeight = 1080, votes = 4).factory.vote(dealId, 0, digest, 1080) }
    }

    @Test
    fun `dispute is finalized as paid with a quorum`() = runTest {
        ActionEnvironment(lastHeight = 1000, votes = 5).execute(OperatorActionType.FINALIZE_DISPUTE) { finalizeDispute(dealId, 0, digest, it) }
    }

    @Test
    fun `dispute is finalized as not paid after the voting deadline`() = runTest {
        assertFailsWith<IllegalArgumentException> { ActionEnvironment(lastHeight = 1079, votes = 4).factory.finalizeDispute(dealId, 0, null, 1079) }
        ActionEnvironment(lastHeight = 1080, votes = 4).execute(OperatorActionType.FINALIZE_DISPUTE) { finalizeDispute(dealId, 0, null, it) }
    }

    @Test
    fun `source and destination disputes of one deal in the same pool are kept apart`() = runTest {
        // The destination dispute is tracked after the source dispute, which is open or already finalized.
        listOf(0L, 1L).forEach { sourceResult ->
            val voting = ActionEnvironment(lastHeight = 1000, votes = 4, sourceResult = sourceResult, paidKind = 1)
            voting.execute(OperatorActionType.VOTE) { vote(dealId, 1, digest, it) }
            assertEquals(listOf(voting.destinationDispute!!.id), voting.spentDisputes)
            val finalizing = ActionEnvironment(lastHeight = 1000, votes = 5, sourceResult = sourceResult, paidKind = 1)
            finalizing.execute(OperatorActionType.FINALIZE_DISPUTE) { finalizeDispute(dealId, 1, digest, it) }
            assertEquals(listOf(finalizing.destinationDispute!!.id), finalizing.spentDisputes)
        }
        // The evidence of the source payment is no evidence for the destination dispute.
        val sourcePaid = ActionEnvironment(lastHeight = 1000, votes = 4, sourceResult = 0, paidKind = 0)
        assertFailsWith<IllegalArgumentException> { sourcePaid.factory.vote(dealId, 1, digest, 1000) }
    }

    @Test
    fun `pool is dissolved`() = runTest {
        val env = ActionEnvironment(lastHeight = 1000)
        env.execute(OperatorActionType.DISSOLVE_POOL) { dissolvePool(List(5, env::stamp), it) }
    }
}

private val secrets = List(8) { BigInteger.valueOf(it + 1L) }
private val keys = secrets.map(RosenSchnorr::publicKey)
private val operatorAddress = Address.fromSigmaBoolean(DLogProtocol.DLogProverInput(secrets[0]).publicImage(), NetworkType.MAINNET)
private val operatorTrees = keys.map(SigmaBridge::p2pkTree).associateBy { SigmaBridge.blake2b256(it.bytes()).toHex() }
private val poolId = "01".repeat(32)
private val disputeToken = "02".repeat(32)
private val operatorToken = "03".repeat(32)
private val vaultId = "04".repeat(32)
private val dealId = "05".repeat(32)
private val dealToken = "06".repeat(32)
private val collateral = "07".repeat(32)
private val digest = ByteArray(32) { 9 }
private val manifest = liveManifest(
    poolId, disputeToken, operatorToken, "08".repeat(32), operatorAddress.toString(), (0x11..0x17).map { "$it".repeat(32) },
)
private val adapter = RosenRuntimeContracts(manifest, "mainnet").adapter(operatorTrees)

/**
 * A pool with one deal committed at height 900 and one source dispute with its voting deadline at height 1080.
 * With [sourceResult] the pool also has a destination dispute, and the votes are in that one.
 */
private class ActionEnvironment(
    private val lastHeight: Int, dealStatus: Long = 0, votes: Int = 0, sourceResult: Long? = null, paidKind: Int = 0,
) {
    private val boxes = mutableMapOf<String, ErgoBox>()
    private val poolRegisters = mapOf(
        4 to BytesListValue(keys), 5 to TreeValue(manifest.emptyTree), 6 to LongsValue(listOf(8, 5, 180, 1, 10_000_000)),
        7 to BytesValue(manifest.uiRecipientHash), 8 to BytesValue(manifest.rsnTokenId.hexToBytes()),
        9 to BytesListValue(listOf(operatorToken.hexToBytes(), disputeToken.hexToBytes())),
    )
    private val tracker = box(manifest.poolScriptHash, 10_000_000, listOf(RosenToken(poolId, 1), RosenToken(disputeToken, 99)), poolRegisters)
    private val permits = keys.mapIndexed { index, key ->
        box(
            manifest.permitScriptHash, 11_000_000, listOf(RosenToken(operatorToken, 1), RosenToken(manifest.rsnTokenId, 1)),
            mapOf(4 to BytesValue(key), 5 to BytesValue(poolId.hexToBytes()), 6 to LongValue(index.toLong()), 7 to LongValue(900)),
        )
    }
    private val vault = box(
        manifest.vaultScriptHash, 100_000_000, listOf(RosenToken(vaultId, 1), RosenToken(collateral, 1_000_000), RosenToken(dealToken, 99)),
        mapOf(
            4 to GroupValue(keys[0]), 5 to TreeValue(manifest.vaultEmptyTree), 6 to LongValue(0), 7 to LongValue(0),
            8 to LongsValue(listOf(0, 0)), 9 to BytesValue(poolId.hexToBytes()),
        ),
    )
    private val deal = box(
        manifest.dealScriptHash, 8_000_000, listOf(RosenToken(dealToken, 1), RosenToken(collateral, 100_000)),
        mapOf(
            4 to BytesValue(dealId.hexToBytes()), 5 to BytesValue(ByteArray(32)),
            6 to BytesListValue(listOf(vaultId, poolId, poolId, poolId).map { it.hexToBytes() } + manifest.uiRecipientHash),
            7 to LongsValue(listOf(1, 100_000, 900, dealStatus, 2000, 2_000_000, 0)), 8 to BytesValue(ByteArray(0)),
        ),
    )
    private val sourceDispute = dispute(0, sourceResult ?: 0, if (sourceResult == null) votes else 0)
    val destinationDispute = sourceResult?.let { dispute(1, 0, votes) }
    var spentDisputes = emptyList<String>()

    private fun dispute(reportKind: Long, result: Long, votes: Int) = box(
        manifest.disputeScriptHash, 1_000_000, listOf(RosenToken(disputeToken, 1)),
        mapOf(
            4 to BytesValue(ByteArray(32)), 5 to BytesValue(ByteArray(40)), 6 to LongsValue(listOf(900, 1080, reportKind, result, 0)),
            7 to BytesListValue(listOf(poolId.hexToBytes(), dealId.hexToBytes())),
            8 to BytesListValue(List(8) { if (it in 1..votes) digest else ByteArray(0) }), 9 to BytesValue(ByteArray(0)),
        ),
    )
    private val indexer = RosenIndexer(manifest).also { indexer ->
        indexer.restore(RosenIndexerSnapshot(
            pools = mapOf(poolId to TrackedPool(tracker, permits.withIndex().associate { it.index to it.value }.toMutableMap())),
            vaults = mapOf(vaultId to TrackedVault(vault)), deals = mapOf(deal.id to TrackedDeal(deal)),
            disputes = listOfNotNull(sourceDispute, destinationDispute).associate { it.id to TrackedDispute(it) }, actions = emptyMap(), lastHeight = lastHeight,
        ))
        listOf(manifest.openDisputeActionNft, manifest.dissolveActionNft).forEach { nft ->
            indexer.registerActionGenesis(box(manifest.actionScripts.getValue(nft), 1_000_000, listOf(RosenToken(nft, 1)), emptyMap()), nft)
        }
    }
    private val avlRegistry = PoolAvlRegistry(manifest).also {
        val genesis = tracker.copy(
            tokens = tracker.tokens + RosenToken(operatorToken, 8),
            registers = tracker.registers + (4 to BytesListValue(List(8) { ByteArray(0) })) + (6 to LongsValue(listOf(0, 5, 180, 1, 10_000_000))),
        )
        it.rebuild(listOf(ChainTransaction("genesis", 1, emptyList(), emptyList(), listOf(genesis))))
    }
    val factory = DefaultControlTransactionFactory(
        indexer, poolId, 0, FundingProvider { minimum -> box(operatorTrees.keys.first(), minimum, emptyList(), emptyMap()) },
        EvidencePolicy { _, reportKind, _ -> require(reportKind == paidKind) { "payment evidence is not registered for this digest" } }, avlRegistry, secrets[0],
    )

    fun stamp(index: Int) = DissolveStamp(
        manifest.deploymentId.toHex(), poolId, tracker.id, index,
        RosenSchnorr.sign(secrets[index], RosenProtocol.dissolveMessage(poolId.hexToBytes(), tracker.id.hexToBytes())).toHex(),
    )

    suspend fun execute(type: OperatorActionType, build: suspend ControlTransactionFactory.(Int) -> ChainTransaction) {
        val store = InMemoryOperatorStore()
        val outbox = ActionOutbox(store, approvalExpirySeconds = 60)
        val node = RosenErgoNode("http://node", HttpClient(MockEngine { request -> respond(accept((request.body as TextContent).text)) }))
        val executor = AppkitTransactionExecutor.create(outbox, store, adapter, "mainnet", operatorAddress.ergoAddress, node, secrets[0])
        val prepared = outbox.prepare(type, factory.build(lastHeight), lastHeight)
        val action = executor.execute(outbox.approve(prepared.id, prepared.requestHash, lastHeight))
        assertEquals(OutboxState.BROADCAST, action.state)
    }

    /** Checks a submitted transaction like the node, for the next block, and returns its id. */
    private fun accept(json: String): String {
        val height = lastHeight + 1
        val decoded = io.circe.parser.`package`.decode(json, JsonCodecsWrapper.ergoLikeTransactionDecoder())
        assertTrue(decoded.isRight, "$decoded")
        val transaction = decoded.toOption().get()
        val inputs = CollectionConverters.asJava(transaction.inputs()).map { boxes.getValue(it.boxId().toHex()) }
        val dataInputs = CollectionConverters.asJava(transaction.dataInputs()).map { boxes.getValue(it.boxId().toHex()) }
        val outputs = CollectionConverters.asJava(transaction.outputs())
        assertEquals(inputs.sumOf { it.value() }, outputs.sumOf { it.value() })
        assertEquals(1_000_000L, outputs.filter { it.ergoTree() == RosenLiveTransactionSupport.minerFeeTree }.sumOf { it.value() })
        outputs.forEach {
            assertTrue(it.value() >= 360L * it.bytes().size, "output is below the minimum value")
            assertTrue(it.creationHeight() in inputs.maxOf { input -> input.creationHeight() }..height, "invalid creation height")
        }
        val preHeader = TestPreHeader(System.currentTimeMillis(), height, SigmaBridge.groupElement(keys[0]))
        inputs.forEachIndexed { index, input ->
            val proof = transaction.inputs().apply(index).spendingProof()
            val context = SigmaBridge.contextWithPreHeader(
                preHeader, SigmaBridge.indexedSeq(inputs), SigmaBridge.indexedSeq(dataInputs), transaction, index, proof.extension(), 3,
            )
            assertEquals("OK true", SigmaBridge.verifyDetail(input.ergoTree(), context, proof, transaction.messageToSign()), "script of input $index")
        }
        spentDisputes = inputs.map { it.id().toHex() }.filter { it == sourceDispute.id || it == destinationDispute?.id }
        return transaction.id()
    }

    private fun box(scriptHash: String, value: Long, tokens: List<RosenToken>, registers: Map<Int, RegisterValue>): RosenBox {
        val model = RosenBox("", scriptHash, value, 900, tokens, registers, String.format("%064x", boxes.size + 1), 0)
        val box = adapter.box(model)
        return model.copy(id = box.id().toHex()).also { boxes[it.id] = box }
    }
}
