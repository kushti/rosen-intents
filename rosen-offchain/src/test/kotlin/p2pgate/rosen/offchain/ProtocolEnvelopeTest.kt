package p2pgate.rosen.offchain

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import p2pgate.monero.MoneroAddress

class ProtocolEnvelopeTest {
    @Test
    fun `canonical JSON sorts nested keys and validates body hash`() {
        val body = JsonObject(mapOf("z" to JsonPrimitive(1), "a" to JsonObject(mapOf("b" to JsonPrimitive(2), "a" to JsonPrimitive(3)))))
        assertEquals("""{"a":{"a":3,"b":2},"z":1}""", CanonicalJson.canonicalText(body))
        val envelope = envelope(body)
        envelope.validate(clockSeconds = 110)
        assertFailsWith<IllegalArgumentException> { envelope.copy(bodyHash = "00".repeat(32)).validate() }
        assertFailsWith<IllegalArgumentException> { envelope.validate(clockSeconds = 120) }
    }

    @Test
    fun `envelope signature survives canonical serialization`() {
        val signed = envelope(JsonObject(mapOf("b" to JsonPrimitive(2), "a" to JsonPrimitive(1)))).sign(BigInteger.ONE)
        val decoded = Json.decodeFromString(ProtocolEnvelope.serializer(), CanonicalJson.canonicalText(Json.parseToJsonElement(Json.encodeToString(ProtocolEnvelope.serializer(), signed))))
        assertTrue(decoded.verifySignature(RosenSchnorr.publicKey(BigInteger.ONE)))
        assertFalse(decoded.copy(body = JsonObject(mapOf("a" to JsonPrimitive(9)))).verifySignature(RosenSchnorr.publicKey(BigInteger.ONE)))
    }

    @Test
    fun `Monero address commitment matches frozen vector and binds role`() {
        val address = MoneroAddress.decodeAddress("42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm")
        val commitment = RosenMonero.addressCommitment(address, RosenMonero.AddressField.SERVICE_DEPOSIT, ByteArray(32) { 1 }, 7, 100_000)
        assertEquals("7552ccf6d21dca2b1a34835efd191ba1283edb59876d7a7fa4bb079d751b0674", commitment.toHex())
        assertFalse(commitment.contentEquals(RosenMonero.addressCommitment(address, RosenMonero.AddressField.RECEIVING, ByteArray(32) { 1 }, 7, 100_000)))
    }

    private fun envelope(body: JsonObject) = ProtocolEnvelope.create(
        deploymentId = "01".repeat(32),
        traceId = "02".repeat(32),
        requestId = "03".repeat(32),
        messageType = MessageTypes.QUOTE_REQUEST,
        body = body,
        sender = "aggregator",
        sentAt = 100,
        expiresAt = 120,
    )
}
