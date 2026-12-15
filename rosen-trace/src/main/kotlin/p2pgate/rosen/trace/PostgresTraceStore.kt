package p2pgate.rosen.trace

import java.sql.DriverManager
import java.util.Properties
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceObservation
import p2pgate.rosen.offchain.TraceRecord

class PostgresTraceStore(jdbcUrl: String, properties: Properties = Properties()) : TraceStore, AutoCloseable {
    private val connection = DriverManager.getConnection(jdbcUrl, properties)
    private val json = Json

    init {
        connection.createStatement().use {
            it.executeUpdate("CREATE TABLE IF NOT EXISTS trace_messages(message_id TEXT PRIMARY KEY, trace_id TEXT NOT NULL, deal_id TEXT, request_id TEXT, message_json TEXT NOT NULL)")
            it.executeUpdate("CREATE TABLE IF NOT EXISTS trace_observations(observation_id TEXT PRIMARY KEY, message_id TEXT NOT NULL, trace_id TEXT NOT NULL, recorded_at BIGINT NOT NULL, observation_json TEXT NOT NULL)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS trace_message_flow ON trace_messages(trace_id)")
            it.executeUpdate("CREATE INDEX IF NOT EXISTS trace_observation_flow ON trace_observations(trace_id, recorded_at)")
        }
    }

    @Synchronized
    override fun record(record: TraceRecord) {
        connection.autoCommit = false
        try {
            connection.prepareStatement(
                "INSERT INTO trace_messages VALUES(?,?,?,?,?) ON CONFLICT(message_id) DO UPDATE SET message_json=EXCLUDED.message_json",
            ).use {
                it.setString(1, record.message.messageId)
                it.setString(2, record.message.traceId)
                it.setString(3, record.message.dealId)
                it.setString(4, record.message.requestId)
                it.setString(5, json.encodeToString(TraceMessage.serializer(), record.message))
                it.executeUpdate()
            }
            connection.prepareStatement("INSERT INTO trace_observations VALUES(?,?,?,?,?) ON CONFLICT(observation_id) DO NOTHING").use {
                it.setString(1, record.observation.observationId)
                it.setString(2, record.observation.messageId)
                it.setString(3, record.observation.traceId)
                it.setLong(4, record.observation.recordedAt)
                it.setString(5, json.encodeToString(TraceObservation.serializer(), record.observation))
                it.executeUpdate()
            }
            connection.commit()
        } catch (t: Throwable) {
            connection.rollback()
            throw t
        }
    }

    override fun load(traceId: String): TraceFlow? = synchronized(this) {
        val messages = mutableListOf<TraceMessage>()
        connection.prepareStatement("SELECT message_json FROM trace_messages WHERE trace_id=? ORDER BY message_id").use {
            it.setString(1, traceId)
            it.executeQuery().use { rs -> while (rs.next()) messages += json.decodeFromString(TraceMessage.serializer(), rs.getString(1)) }
        }
        if (messages.isEmpty()) return@synchronized null
        val observations = mutableListOf<TraceObservation>()
        connection.prepareStatement("SELECT observation_json FROM trace_observations WHERE trace_id=? ORDER BY recorded_at, observation_id").use {
            it.setString(1, traceId)
            it.executeQuery().use { rs -> while (rs.next()) observations += json.decodeFromString(TraceObservation.serializer(), rs.getString(1)) }
        }
        TraceFlow(traceId, messages.associateWith { message -> observations.filter { it.messageId == message.messageId } }.toSortedMap(compareBy({ it.sentAt }, { it.messageId })))
    }

    override fun traceIds(): List<String> = synchronized(this) {
        connection.createStatement().use {
            it.executeQuery("SELECT DISTINCT trace_id FROM trace_messages ORDER BY trace_id").use { rs ->
                generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
            }
        }
    }

    override fun close() = connection.close()
}
