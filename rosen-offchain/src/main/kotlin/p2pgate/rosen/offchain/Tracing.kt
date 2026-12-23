package p2pgate.rosen.offchain

import kotlinx.serialization.Serializable
import p2pgate.dealprotocol.Blake2b256
import java.util.concurrent.atomic.AtomicLong

private val traceObservationSequence = AtomicLong()

@Serializable
enum class TraceTransport { HTTPS, NOSTR, WORKER, ERGO }

@Serializable
enum class TracePhase { SEND, RECEIVE, VALIDATION, PROCESSING, COMPLETE, ERROR }

@Serializable
enum class TraceMode { METADATA, FULL }

@Serializable
data class TraceMessage(
    val messageId: String,
    val traceId: String,
    val deploymentId: String,
    val dealId: String? = null,
    val requestId: String? = null,
    val parentMessageId: String? = null,
    val messageType: String,
    val version: Int = 1,
    val sourceActor: String,
    val destinationActor: String,
    val transport: TraceTransport,
    val endpoint: String? = null,
    val protocolObjectId: String? = null,
    val payloadHash: String,
    val payload: String? = null,
    val encrypted: Boolean = false,
    val sentAt: Long,
    val expiresAt: Long? = null,
)

@Serializable
data class TraceObservation(
    val observationId: String,
    val messageId: String,
    val traceId: String,
    val phase: TracePhase,
    val actor: String,
    val transport: TraceTransport,
    val endpoint: String? = null,
    val status: String,
    val error: String? = null,
    val retry: Int = 0,
    val recordedAt: Long,
)

@Serializable
data class TraceRecord(val message: TraceMessage, val observation: TraceObservation)

/** Receives paired protocol message and observation records for tracing. */
fun interface TraceSink {
    fun record(record: TraceRecord)
}

/** Trace sink that discards all records. */
object NoOpTraceSink : TraceSink {
    override fun record(record: TraceRecord) = Unit
}

fun traceMessage(
    envelope: ProtocolEnvelope,
    sourceActor: String,
    destinationActor: String,
    transport: TraceTransport,
    endpoint: String?,
    payload: String?,
    encrypted: Boolean,
): TraceMessage {
    val publicPayload = CanonicalJson.canonicalText(envelope.body)
    return TraceMessage(
        messageId = envelope.requestId,
        traceId = envelope.traceId,
        deploymentId = envelope.deploymentId,
        dealId = envelope.body["dealId"]?.toString()?.trim('"'),
        requestId = envelope.requestId,
        parentMessageId = envelope.parentMessageId,
        messageType = envelope.messageType,
        sourceActor = sourceActor,
        destinationActor = destinationActor,
        transport = transport,
        endpoint = endpoint,
        protocolObjectId = envelope.requestId,
        payloadHash = Blake2b256.digest((payload ?: publicPayload).encodeToByteArray()).toHex(),
        payload = payload,
        encrypted = encrypted,
        sentAt = envelope.sentAt.toLong(),
        expiresAt = envelope.expiresAt.toLong(),
    )
}

fun traceObservation(
    message: TraceMessage,
    phase: TracePhase,
    actor: String,
    status: String,
    recordedAt: Long,
    error: String? = null,
    retry: Int = 0,
): TraceObservation = TraceObservation(
    observationId = Blake2b256.digest(
        message.messageId.hexToBytes(), phase.name.encodeToByteArray(), actor.encodeToByteArray(),
        status.encodeToByteArray(), recordedAt.toString().encodeToByteArray(), retry.toString().encodeToByteArray(),
        traceObservationSequence.incrementAndGet().toString().encodeToByteArray(),
    ).toHex(),
    messageId = message.messageId,
    traceId = message.traceId,
    phase = phase,
    actor = actor,
    transport = message.transport,
    endpoint = message.endpoint,
    status = status,
    error = error,
    retry = retry,
    recordedAt = recordedAt,
)
