package p2pgate.rosen.offchain
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
private data class RegisterDto(val type: String, val value: String, val values: List<String> = emptyList())
@Serializable
private data class TokenDto(val id: String, val amount: Long)
@Serializable
private data class BoxDto(
    val id: String,
    val scriptHash: String,
    val value: Long,
    val creationHeight: Int,
    val tokens: List<TokenDto>,
    val registers: Map<Int, RegisterDto>,
    val transactionId: String,
    val outputIndex: Int? = null,
)
@Serializable
private data class TransactionDto(
    val id: String,
    val height: Int,
    val inputs: List<BoxDto>,
    val dataInputs: List<BoxDto>,
    val outputs: List<BoxDto>,
    val context: Map<Int, Map<Int, String>>,
    val signatureLists: Map<Int, Map<Int, List<String>>>,
)
@Serializable
private data class PoolDto(val box: BoxDto, val permits: Map<Int, BoxDto>)
@Serializable
private data class SnapshotDto(
    val version: Int,
    val pools: Map<String, PoolDto>,
    val vaults: Map<String, BoxDto>,
    val deals: Map<String, BoxDto>,
    val disputes: Map<String, BoxDto>,
    val actions: Map<String, BoxDto>,
    val lastHeight: Int,
    val dissolvedPools: Set<String> = emptySet(),
)

/** Serializes transactions and versioned indexer snapshots with stable hex encodings. */
object RosenStateCodec {
    private val json = Json

    fun encodeTransaction(transaction: ChainTransaction): String =
        json.encodeToString(TransactionDto.serializer(), transaction.toDto())

    fun decodeTransaction(encoded: String): ChainTransaction =
        json.decodeFromString(TransactionDto.serializer(), encoded).toModel()

    fun encodeSnapshot(snapshot: RosenIndexerSnapshot): String =
        json.encodeToString(SnapshotDto.serializer(), snapshot.toDto())

    fun decodeSnapshot(encoded: String): RosenIndexerSnapshot {
        val dto = json.decodeFromString(SnapshotDto.serializer(), encoded)
        require(dto.version == 1) { "unsupported Rosen snapshot version ${dto.version}" }
        return RosenIndexerSnapshot(
            pools = dto.pools.mapValues { (_, pool) -> TrackedPool(pool.box.toModel(), pool.permits.mapValues { it.value.toModel() }.toMutableMap()) },
            vaults = dto.vaults.mapValues { TrackedVault(it.value.toModel()) },
            deals = dto.deals.mapValues { TrackedDeal(it.value.toModel()) },
            disputes = dto.disputes.mapValues { TrackedDispute(it.value.toModel()) },
            actions = dto.actions.mapValues { it.value.toModel() },
            lastHeight = dto.lastHeight,
            dissolvedPools = dto.dissolvedPools,
        )
    }

    private fun RosenIndexerSnapshot.toDto() = SnapshotDto(
        version = 1,
        pools = pools.mapValues { PoolDto(it.value.box.toDto(), it.value.permits.mapValues { permit -> permit.value.toDto() }) },
        vaults = vaults.mapValues { it.value.box.toDto() },
        deals = deals.mapValues { it.value.box.toDto() },
        disputes = disputes.mapValues { it.value.box.toDto() },
        actions = actions.mapValues { it.value.toDto() },
        lastHeight = lastHeight,
        dissolvedPools = dissolvedPools,
    )

    private fun ChainTransaction.toDto() = TransactionDto(
        id, height, inputs.map { it.toDto() }, dataInputs.map { it.toDto() }, outputs.map { it.toDto() },
        context.mapValues { it.value.mapValues { value -> value.value.toHex() } },
        signatureLists.mapValues { entry -> entry.value.mapValues { it.value.map(ByteArray::toHex) } },
    )

    private fun TransactionDto.toModel() = ChainTransaction(
        id, height, inputs.map { it.toModel() }, dataInputs.map { it.toModel() }, outputs.map { it.toModel() },
        context.mapValues { it.value.mapValues { value -> value.value.hexToBytes() } },
        signatureLists.mapValues { entry -> entry.value.mapValues { it.value.map(String::hexToBytes) } },
    )

    private fun RosenBox.toDto() = BoxDto(
        id, scriptHash, value, creationHeight, tokens.map { TokenDto(it.id, it.amount) },
        registers.mapValues { (_, register) ->
            when (register) {
                is BytesValue -> RegisterDto("bytes", register.bytes.toHex())
                is LongValue -> RegisterDto("long", register.value.toString())
                is LongsValue -> RegisterDto("longs", "", register.values.map(Long::toString))
                is BytesListValue -> RegisterDto("byteLists", "", register.values.map(ByteArray::toHex))
                is TreeValue -> RegisterDto("tree", register.encoded.toHex())
                is GroupValue -> RegisterDto("group", register.compressed.toHex())
            }
        },
        transactionId,
        outputIndex,
    )

    private fun BoxDto.toModel() = RosenBox(
        id, scriptHash, value, creationHeight, tokens.map { RosenToken(it.id, it.amount) },
        registers.mapValues { (_, register) ->
            when (register.type) {
                "bytes" -> BytesValue(register.value.hexToBytes())
                "long" -> LongValue(register.value.toLong())
                "longs" -> LongsValue(register.values.map(String::toLong))
                "byteLists" -> BytesListValue(register.values.map(String::hexToBytes))
                "tree" -> TreeValue(register.value.hexToBytes())
                "group" -> GroupValue(register.value.hexToBytes())
                else -> throw IllegalArgumentException("unknown register type ${register.type}")
            }
        },
        transactionId,
        outputIndex,
    )
}
