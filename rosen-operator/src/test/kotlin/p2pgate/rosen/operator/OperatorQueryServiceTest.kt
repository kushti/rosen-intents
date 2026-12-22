package p2pgate.rosen.operator

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceObservation
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceRecord
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.trace.InMemoryTraceStore

class OperatorQueryServiceTest {
    @Test
    fun `trace and errors redact payloads transaction ids and addresses`() {
        val store = InMemoryOperatorStore()
        val traces = InMemoryTraceStore()
        val runtime = OperatorRuntimeState("04".repeat(32), "01".repeat(32), 0, setOf(OperatorRole.ATTESTATION), false, 1)
        val sensitive = "ab".repeat(32)
        val message = TraceMessage(
            sensitive, sensitive, runtime.deploymentId, requestId = sensitive, messageType = "PaymentStampRequest",
            sourceActor = "vault", destinationActor = "operator", transport = TraceTransport.NOSTR,
            payloadHash = sensitive, payload = "private payload", sentAt = 10,
        )
        val observation = TraceObservation("observation", sensitive, sensitive, TracePhase.ERROR, "operator", TraceTransport.NOSTR, null, "failed", "bad $sensitive", recordedAt = 10)
        traces.record(TraceRecord(message, observation))
        store.recordAudit(AuditRecord(0, "test", "tool", "{}", "bad $sensitive", false, 10))
        val query = OperatorQueryService(p2pgate.rosen.offchain.RosenIndexer(operatorTestManifest()), store, runtime, null, traces)
        val trace = query.trace(sensitive)!!
        assertNull(trace.messages.single().message.payload)
        assertFalse(trace.toString().contains("private payload"))
        assertFalse(query.recentErrors(10).single().result.contains(sensitive))
        assertTrue(query.recentErrors(10).single().result.contains("redacted"))
    }

    @Test
    fun `dissolved pool remains queryable and disables automation readiness`() {
        val store = InMemoryOperatorStore()
        val runtime = OperatorRuntimeState("04".repeat(32), "01".repeat(32), 0, setOf(OperatorRole.ATTESTATION), false, 0).apply {
            chainHeight = 10
            nodeHeight = 10
            ergoNodeUp = true
            poolDissolved = true
        }
        val indexer = p2pgate.rosen.offchain.RosenIndexer(operatorTestManifest()).also {
            it.dissolvedPools += runtime.poolId
        }
        val query = OperatorQueryService(indexer, store, runtime, null, null)
        assertTrue(query.poolState().dissolved)
        assertTrue(query.status().poolDissolved)
        assertFalse(query.ready().automationReady)
    }
}
