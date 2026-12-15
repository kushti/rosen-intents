package p2pgate.rosen.trace

import kotlinx.serialization.Serializable
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceObservation
import p2pgate.rosen.offchain.TraceRecord

@Serializable
data class TraceFlow(val traceId: String, val messages: Map<TraceMessage, List<TraceObservation>>)

interface TraceStore {
    fun record(record: TraceRecord)
    fun load(traceId: String): TraceFlow?
    fun traceIds(): List<String>
}

class InMemoryTraceStore : TraceStore {
    private val messages = mutableMapOf<String, TraceMessage>()
    private val observations = mutableMapOf<String, TraceObservation>()

    @Synchronized
    override fun record(record: TraceRecord) {
        messages[record.message.messageId] = record.message
        observations[record.observation.observationId] = record.observation
    }

    @Synchronized
    override fun load(traceId: String): TraceFlow? {
        if (messages.values.none { it.traceId == traceId }) return null
        val grouped = messages.values.filter { it.traceId == traceId }.associateWith { message ->
            observations.values.filter { it.messageId == message.messageId }.sortedWith(compareBy({ it.recordedAt }, { it.observationId }))
        }
        return TraceFlow(traceId, grouped.toSortedMap(compareBy({ it.sentAt }, { it.messageId })))
    }

    @Synchronized
    override fun traceIds(): List<String> = messages.values.map { it.traceId }.distinct().sorted()
}
