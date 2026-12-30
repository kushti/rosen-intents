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
/** Chain-independent box model used by transaction construction, indexing, and AppKit conversion. */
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

/** Script, token, fee, reserve, and timing parameters for one Rosen deployment. */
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

/** Chain-independent transaction model carrying boxes, context variables, and signature lists. */
data class ChainTransaction(
    val id: String,
    val height: Int,
    val inputs: List<RosenBox>,
    val dataInputs: List<RosenBox>,
    val outputs: List<RosenBox>,
    val context: Map<Int, Map<Int, ByteArray>> = emptyMap(),
    val signatureLists: Map<Int, Map<Int, List<ByteArray>>> = emptyMap(),
) {
    /** Variables that the script of [input] reads. Builders may set shared variables once, on input 0. */
    fun variables(input: Int): Map<Int, ByteArray> = context[0].orEmpty() + context[input].orEmpty()

    /** Signature lists that the script of [input] reads, with the same sharing rule as [variables]. */
    fun signatures(input: Int): Map<Int, List<ByteArray>> = signatureLists[0].orEmpty() + signatureLists[input].orEmpty()
}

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

internal fun List<RosenToken>.withTokenAmount(index: Int, amount: Long, dropZero: Boolean = false): List<RosenToken> {
    require(index in indices) { "missing token $index" }
    return mapIndexedNotNull { current, token ->
        if (current != index) token else token.copy(amount = amount).takeUnless { dropZero && amount == 0L }
    }
}

internal fun List<RosenToken>.withTokenDelta(index: Int, delta: Long, dropZero: Boolean = false): List<RosenToken> =
    withTokenAmount(index, get(index).amount + delta, dropZero)

internal infix fun List<ByteArray>.sameBytes(other: List<ByteArray>): Boolean =
    size == other.size && indices.all { this[it].contentEquals(other[it]) }

internal fun registerValuesEqual(left: Map<Int, RegisterValue>, right: Map<Int, RegisterValue>): Boolean {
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

internal fun RosenBox.disputeKey(): ByteArray = byteLists(6)[0] + longBytes(longs(7)[0])
