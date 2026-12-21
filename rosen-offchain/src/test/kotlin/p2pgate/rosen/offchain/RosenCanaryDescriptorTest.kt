package p2pgate.rosen.offchain

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class RosenCanaryDescriptorTest {
    @Test
    fun `descriptor validates deployment and computes exact canary costs`() {
        val descriptor = exampleRosenCanaryDescriptor()
        val report = descriptor.validate()
        assertEquals(56, report.transactionCount)
        assertEquals(56_000_000L, report.minerFeesNanoErg)
        assertEquals(32_000_000L, report.lockedStakeNanoErg)
        assertEquals(800_000L, report.lockedRsnAmount)
        assertEquals(9_000_000L, report.sealedVaultNanoErg)
        assertEquals(descriptor.deploymentId.hexToBytes().toHex(), descriptor.deploymentManifest().deploymentId.toHex())

        val restored = Json.decodeFromString(RosenCanaryDescriptor.serializer(), Json.encodeToString(RosenCanaryDescriptor.serializer(), descriptor))
        assertEquals(descriptor, restored)
        assertFailsWith<IllegalArgumentException> {
            descriptor.copy(caps = descriptor.caps.copy(maxMinerFeesNanoErg = 1_000_000)).validate()
        }
        assertFailsWith<IllegalArgumentException> { descriptor.copy(network = "testnet").validate() }
        assertFailsWith<IllegalArgumentException> { descriptor.copy(activatedVersion = 2).validate() }
    }

    @Test
    fun `synthetic direct stage requires no Monero funds and scales transaction costs`() {
        val descriptor = exampleRosenCanaryDescriptor()
        val synthetic = descriptor.copy(
            dealCount = 1,
            evidenceMode = RosenEvidenceMode.SYNTHETIC,
            caps = descriptor.caps.copy(maxSourcePiconero = "0", maxDestinationPiconero = "0"),
        )
        val direct = synthetic.validate()
        assertEquals(37, direct.transactionCount)
        assertEquals(37_000_000L, direct.minerFeesNanoErg)
        assertEquals(RosenEvidenceMode.SYNTHETIC, direct.evidenceMode)
        assertEquals(47, synthetic.copy(dealCount = 2).costReport().transactionCount)
        assertEquals(51, synthetic.copy(dealCount = 3).costReport().transactionCount)
        assertEquals(56, synthetic.copy(dealCount = 4).costReport().transactionCount)
        assertFailsWith<IllegalArgumentException> {
            synthetic.copy(evidenceMode = RosenEvidenceMode.REAL).validate()
        }
        assertFailsWith<IllegalArgumentException> { synthetic.copy(dealCount = 0).validate() }
    }

    @Test
    fun `mainnet preflight checks activation and real box indexes`() = runBlocking {
        val client = HttpClient(MockEngine { request ->
            val body = if (request.url.encodedPath == "/info") {
                """{"network":"mainnet","fullHeight":123456,"parameters":{"blockVersion":4}}"""
            } else {
                "[]"
            }
            respond(body, headers = headersOf("Content-Type" to listOf(ContentType.Application.Json.toString())))
        })
        RosenErgoNode("http://node.test", client).use { node ->
            val result = verifyMainnetNode(exampleRosenCanaryDescriptor(), node)
            assertEquals("mainnet", result.network)
            assertEquals(4, result.blockVersion)
            assertEquals(123456L, result.fullHeight)
            assertEquals(0, result.indexedPoolBoxes)
            assertEquals(0, result.indexedFundingBoxes)
        }
    }
}
