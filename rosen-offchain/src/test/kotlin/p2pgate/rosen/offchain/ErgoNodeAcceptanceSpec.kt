package p2pgate.rosen.offchain

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.ergoplatform.appkit.NetworkType
import org.ergoplatform.appkit.RestApiErgoClient
import org.ergoplatform.appkit.SignedTransaction
import org.junit.jupiter.api.Assumptions.assumeTrue
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.trace.InMemoryTraceStore

class ErgoNodeAcceptanceSpec {
    @Test
    fun `testnet node accepts and confirms signed Rosen lifecycle`() = runBlocking {
        assumeTrue(System.getProperty("rosen.liveErgo") == "true")
        val nodeUrl = System.getenv("ROSEN_TESTNET_NODE_URL")
        val fixturePath = System.getenv("ROSEN_TESTNET_SIGNED_FIXTURE")
        assumeTrue(!nodeUrl.isNullOrBlank() && !fixturePath.isNullOrBlank())
        val fixture = Json.decodeFromString(LiveFixture.serializer(), File(fixturePath).readText())
        require(fixture.network == "testnet")
        require(fixture.transactions.keys == setOf("commit", "sourceReport", "serviceMerge"))

        val traceStore = InMemoryTraceStore()
        RosenErgoNode(nodeUrl).use { node ->
            fixture.transactions.forEach { (label, transactionJson) ->
                val signed = RestApiErgoClient.createWithoutExplorer(nodeUrl, NetworkType.TESTNET, "").execute { ctx ->
                    ctx.signedTxFromJson(transactionJson)
                }
                val message = traceMessage(fixture, label, signed, nodeUrl)
                traceStore.record(record(message, TracePhase.SEND, "broadcast"))
                val returnedId = RestApiErgoClient.createWithoutExplorer(nodeUrl, NetworkType.TESTNET, "").execute { ctx ->
                    ctx.sendTransaction(signed)
                }
                assertEquals(signed.id, returnedId)
                val outputIds = signed.outputsToSpend.map { it.id.toString() }
                val confirmed = node.waitForUnspent(outputIds)
                signed.outputsToSpend.forEach { output ->
                    val box = confirmed.getValue(output.id.toString())
                    assertEquals(output.value, box.getValue("value").jsonPrimitive.long)
                    assertTrue(box.getValue("ergoTree").jsonPrimitive.content.equals(output.ergoTree.bytes().toHex(), ignoreCase = true))
                }
                traceStore.record(record(message, TracePhase.COMPLETE, "confirmed"))
            }
            fixture.invalid?.let { invalidJson ->
                val invalid = RestApiErgoClient.createWithoutExplorer(nodeUrl, NetworkType.TESTNET, "").execute { ctx ->
                    ctx.signedTxFromJson(invalidJson)
                }
                assertFailsWith<Exception> {
                    RestApiErgoClient.createWithoutExplorer(nodeUrl, NetworkType.TESTNET, "").execute { ctx ->
                        ctx.sendTransaction(invalid)
                    }
                }
            }
        }
        assertEquals(listOf(fixture.traceId), traceStore.traceIds())
        val flow = traceStore.load(fixture.traceId)!!
        assertEquals(3, flow.messages.values.count { observations -> observations.any { it.phase == TracePhase.COMPLETE && it.status == "confirmed" } })
    }

    private fun traceMessage(fixture: LiveFixture, label: String, transaction: SignedTransaction, nodeUrl: String) = TraceMessage(
        messageId = transaction.id, traceId = fixture.traceId, deploymentId = fixture.deploymentId,
        messageType = "ErgoTransaction", sourceActor = "live-acceptance", destinationActor = "ergo-node",
        transport = TraceTransport.ERGO, endpoint = nodeUrl, protocolObjectId = label,
        payloadHash = Blake2b256.digest(transaction.id.encodeToByteArray()).toHex(), sentAt = System.currentTimeMillis() / 1000,
    )

    private fun record(message: TraceMessage, phase: TracePhase, status: String) = TraceRecord(
        message, traceObservation(message, phase, "live-acceptance", status, System.currentTimeMillis() / 1000),
    )
}

@Serializable
private data class LiveFixture(
    val network: String,
    val traceId: String,
    val deploymentId: String,
    val transactions: Map<String, String>,
    val invalid: String? = null,
)
