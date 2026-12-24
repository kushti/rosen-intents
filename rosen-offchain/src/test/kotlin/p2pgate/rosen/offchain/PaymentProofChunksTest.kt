package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.nostr.Nip59
import p2pgate.rosen.offchain.nostr.NostrEvent

class PaymentProofChunksTest {
    @Test
    fun `small proof retains single unannotated message`() {
        val chunk = PaymentProofChunks.split("small-proof").single()
        assertEquals("small-proof", chunk.text)
        assertEquals(0, chunk.index)
        assertEquals(1, chunk.count)
        assertNull(chunk.digest)
    }

    @Test
    fun `large proof reassembles out of order with duplicate chunks`() {
        val proof = "ab".repeat(40_000)
        val chunks = PaymentProofChunks.split(proof)
        assertEquals(4, chunks.size)
        assertTrue(chunks.all { it.digest == PaymentProofChunks.digest(proof) })
        val assembler = PaymentProofChunkAssembler()
        var assembly: PaymentProofAssembly? = null
        chunks.reversed().forEach { chunk ->
            assembly = assembler.add("deal", chunk, 1_000, 100)
            if (chunk.index == 0) assembler.add("deal", chunk, 1_000, 100)
        }
        assertEquals(proof, assembly?.proof)
    }

    @Test
    fun `conflicting chunks bad digest count and expiry are rejected`() {
        val chunks = PaymentProofChunks.split("cd".repeat(20_000))
        val assembler = PaymentProofChunkAssembler()
        assembler.add("deal", chunks[0], 1_000, 100)
        assertFailsWith<IllegalArgumentException> {
            assembler.add("deal", chunks[1].copy(text = "ee"), 1_000, 100)
        }
        assertFailsWith<IllegalArgumentException> {
            assembler.add("other", chunks[0].copy(count = 17), 1_000, 100)
        }
        assertFailsWith<IllegalArgumentException> {
            assembler.add("other", chunks[0], 100, 100)
        }
        val badDigest = PaymentProofChunkAssembler()
        chunks.forEachIndexed { index, chunk ->
            if (index == chunks.lastIndex) {
                assertFailsWith<IllegalArgumentException> {
                    badDigest.add("bad", chunk.copy(text = chunk.text.dropLast(1) + if (chunk.text.last() == 'c') 'd' else 'c'), 1_000, 100)
                }
            } else {
                badDigest.add("bad", chunk, 1_000, 100)
            }
        }
    }

    @Test
    fun `maximum receipt fits actual encrypted Nostr envelopes`() {
        val proof = "ab".repeat(128 * 1024)
        val chunks = PaymentProofChunks.split(proof)
        val sender = BigInteger("123456789abcdef", 16)
        val recipient = BigInteger("987654321fedcba", 16)
        val assembler = PaymentProofChunkAssembler()
        var assembled: String? = null
        chunks.forEach { chunk ->
            val body = JsonObject(buildMap {
                put("dealId", JsonPrimitive("01".repeat(32)))
                put("proof", JsonPrimitive(chunk.text))
                put("proofChunkIndex", JsonPrimitive(chunk.index))
                put("proofChunkCount", JsonPrimitive(chunk.count))
                put("proofDigest", JsonPrimitive(chunk.digest))
            })
            val envelope = ProtocolEnvelope.create(
                "02".repeat(32), "03".repeat(32), "04".repeat(32), MessageTypes.PAYMENT_STAMP_REQUEST,
                body, "test", 100, 1_000,
            )
            val rumor = NostrEvent.unsigned(
                Bip340.publicKey(sender), 100, 24107, emptyList(), Json.encodeToString(ProtocolEnvelope.serializer(), envelope),
            )
            val wrap = Nip59.wrap(rumor, sender, Bip340.publicKey(recipient), 100)
            val received = Json.decodeFromString(
                ProtocolEnvelope.serializer(), Nip59.unwrap(wrap, recipient).content,
            )
            val receivedChunk = PaymentProofChunk(
                received.body.getValue("proof").jsonPrimitive.content,
                received.body.getValue("proofChunkIndex").jsonPrimitive.int,
                received.body.getValue("proofChunkCount").jsonPrimitive.int,
                received.body.getValue("proofDigest").jsonPrimitive.content,
            )
            assembled = assembler.add("maximum", receivedChunk, 1_000, 100).proof ?: assembled
        }
        assertEquals(proof, assembled)
    }
}
