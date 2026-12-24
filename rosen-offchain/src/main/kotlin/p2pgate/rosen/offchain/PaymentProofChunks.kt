package p2pgate.rosen.offchain

import p2pgate.dealprotocol.Blake2b256

private const val PROOF_CHUNK_CHARS = 24 * 1024
private const val MAX_PROOF_CHARS = 128 * 1024 * 2
private const val MAX_PROOF_CHUNKS = 16
private const val MAX_ASSEMBLIES = 64

data class PaymentProofChunk(
    val text: String,
    val index: Int = 0,
    val count: Int = 1,
    val digest: String? = null,
)

data class PaymentProofAssembly(val received: Int, val required: Int, val proof: String? = null)

object PaymentProofChunks {
    fun split(proof: String?): List<PaymentProofChunk> {
        val value = proof.orEmpty()
        if (value.length <= PROOF_CHUNK_CHARS) return listOf(PaymentProofChunk(value))
        require(value.length <= MAX_PROOF_CHARS) { "payment proof is too large" }
        val digest = digest(value)
        return value.chunked(PROOF_CHUNK_CHARS).mapIndexed { index, text ->
            PaymentProofChunk(text, index, (value.length + PROOF_CHUNK_CHARS - 1) / PROOF_CHUNK_CHARS, digest)
        }.also { require(it.size <= MAX_PROOF_CHUNKS) { "too many payment proof chunks" } }
    }

    fun digest(proof: String): String = Blake2b256.digest(proof.encodeToByteArray()).toHex()
}

class PaymentProofChunkAssembler {
    private data class Group(
        val count: Int,
        val digest: String,
        val expiresAt: Long,
        val chunks: MutableMap<Int, String> = mutableMapOf(),
    )

    private val groups = object : LinkedHashMap<String, Group>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Group>?): Boolean = size > MAX_ASSEMBLIES
    }

    @Synchronized
    fun add(key: String, chunk: PaymentProofChunk, expiresAt: Long, now: Long): PaymentProofAssembly {
        require(chunk.count in 2..MAX_PROOF_CHUNKS && chunk.index in 0 until chunk.count) { "invalid payment proof chunk position" }
        val digest = requireNotNull(chunk.digest) { "payment proof digest is required" }
        require(digest.length == 64 && runCatching { digest.hexToBytes() }.isSuccess) { "invalid payment proof digest" }
        require(chunk.text.length <= PROOF_CHUNK_CHARS && expiresAt > now) { "invalid payment proof chunk" }
        groups.entries.removeIf { it.value.expiresAt <= now }
        val existing = groups[key]
        if (existing != null && (existing.count != chunk.count || existing.digest != digest || existing.expiresAt != expiresAt)) {
            groups.remove(key)
            throw IllegalArgumentException("conflicting payment proof chunks")
        }
        val group = existing ?: Group(chunk.count, digest, expiresAt).also { groups[key] = it }
        val previous = group.chunks.put(chunk.index, chunk.text)
        if (previous != null && previous != chunk.text) {
            groups.remove(key)
            throw IllegalArgumentException("conflicting payment proof chunk")
        }
        if (group.chunks.size != group.count) return PaymentProofAssembly(group.chunks.size, group.count)
        val proof = (0 until group.count).joinToString("") { group.chunks.getValue(it) }
        groups.remove(key)
        require(proof.length <= MAX_PROOF_CHARS && PaymentProofChunks.digest(proof) == digest) { "payment proof digest mismatch" }
        return PaymentProofAssembly(group.count, group.count, proof)
    }

    @Synchronized
    fun remove(key: String) {
        groups.remove(key)
    }
}
