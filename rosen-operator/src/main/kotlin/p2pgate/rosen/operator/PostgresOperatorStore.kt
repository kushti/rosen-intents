package p2pgate.rosen.operator

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Properties
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.RosenIndexerSnapshot

class PostgresOperatorStore(jdbcUrl: String, properties: Properties = Properties()) : OperatorStore {
    private val connection = DriverManager.getConnection(jdbcUrl, properties).apply { autoCommit = false }

    init {
        transaction {
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_chain_cursor(id INTEGER PRIMARY KEY, height INTEGER NOT NULL, header_id TEXT)")
                statement.executeUpdate("ALTER TABLE operator_chain_cursor ADD COLUMN IF NOT EXISTS header_id TEXT")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_chain_blocks(height INTEGER PRIMARY KEY, block_id TEXT NOT NULL)")
                statement.executeUpdate("INSERT INTO operator_chain_cursor(id,height) VALUES(1,-1) ON CONFLICT(id) DO NOTHING")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_chain_transactions(height INTEGER NOT NULL, position INTEGER NOT NULL, tx_id TEXT NOT NULL UNIQUE, payload TEXT NOT NULL, PRIMARY KEY(height,position))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_snapshots(height INTEGER PRIMARY KEY, payload TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_nostr_events(event_id TEXT PRIMARY KEY, outcome TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                statement.executeUpdate("INSERT INTO operator_meta(key,value) VALUES('automationPaused','false') ON CONFLICT(key) DO NOTHING")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_actions(id TEXT PRIMARY KEY, type TEXT NOT NULL, state TEXT NOT NULL, payload TEXT NOT NULL, request_hash TEXT NOT NULL, state_version INTEGER NOT NULL, expires_at BIGINT NOT NULL, signed_bytes TEXT, signed_json TEXT, broadcast_id TEXT, error TEXT, created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)")
                statement.executeUpdate("ALTER TABLE operator_actions ADD COLUMN IF NOT EXISTS signed_json TEXT")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_action_inputs(action_id TEXT NOT NULL, box_id TEXT NOT NULL, active BOOLEAN NOT NULL, PRIMARY KEY(action_id,box_id))")
                statement.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS operator_active_input_unique ON operator_action_inputs(box_id) WHERE active")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_control_approvals(id TEXT PRIMARY KEY, kind TEXT NOT NULL, request_hash TEXT NOT NULL, state_version INTEGER NOT NULL, expires_at BIGINT NOT NULL, executed BOOLEAN NOT NULL, cancelled BOOLEAN NOT NULL, created_at BIGINT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS operator_audit(sequence BIGSERIAL PRIMARY KEY, actor TEXT NOT NULL, tool TEXT NOT NULL, arguments TEXT NOT NULL, result TEXT NOT NULL, success BOOLEAN NOT NULL, recorded_at BIGINT NOT NULL)")
            }
        }
    }

    override fun cursorHeight(): Int = transaction {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT height FROM operator_chain_cursor WHERE id=1").use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }
    }

    override fun cursorHeaderId(): String? = transaction {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT header_id FROM operator_chain_cursor WHERE id=1").use { rs ->
                check(rs.next())
                rs.getString(1)
            }
        }
    }

    override fun blockIdAt(height: Int): String? = transaction { readBlockId(height) }

    override fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?) = transaction {
        val height = block.height
        val transactions = block.transactions
        connection.prepareStatement("DELETE FROM operator_chain_transactions WHERE height=?").use {
            it.setInt(1, height)
            it.executeUpdate()
        }
        transactions.forEachIndexed { position, transaction ->
            connection.prepareStatement("INSERT INTO operator_chain_transactions(height,position,tx_id,payload) VALUES(?,?,?,?)").use {
                it.setInt(1, height)
                it.setInt(2, position)
                it.setString(3, transaction.id)
                it.setString(4, OperatorStateCodec.encodeTransaction(transaction))
                it.executeUpdate()
            }
        }
        upsertCursor(height, block.id)
        connection.prepareStatement("INSERT INTO operator_chain_blocks(height,block_id) VALUES(?,?) ON CONFLICT(height) DO UPDATE SET block_id=EXCLUDED.block_id").use {
            it.setInt(1, height)
            it.setString(2, block.id)
            it.executeUpdate()
        }
        if (snapshot != null) upsertSnapshot(height, snapshot)
    }

    override fun latestSnapshot(): RosenIndexerSnapshot? = transaction {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT payload FROM operator_snapshots ORDER BY height DESC LIMIT 1").use { rs ->
                if (rs.next()) OperatorStateCodec.decodeSnapshot(rs.getString(1)) else null
            }
        }
    }

    override fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot? = transaction {
        connection.prepareStatement("SELECT payload FROM operator_snapshots WHERE height<=? ORDER BY height DESC LIMIT 1").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> if (rs.next()) OperatorStateCodec.decodeSnapshot(rs.getString(1)) else null }
        }
    }

    override fun journalAfter(height: Int): List<ChainTransaction> = transaction {
        connection.prepareStatement("SELECT payload FROM operator_chain_transactions WHERE height>? ORDER BY height,position").use {
            it.setInt(1, height)
            it.executeQuery().use { rs ->
                generateSequence { if (rs.next()) OperatorStateCodec.decodeTransaction(rs.getString(1)) else null }.toList()
            }
        }
    }

    override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) = transaction {
        connection.prepareStatement("DELETE FROM operator_chain_transactions WHERE height>?").use {
            it.setInt(1, height)
            it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM operator_snapshots WHERE height>?").use {
            it.setInt(1, height)
            it.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM operator_chain_blocks WHERE height>?").use {
            it.setInt(1, height)
            it.executeUpdate()
        }
        upsertSnapshot(height, snapshot)
        upsertCursor(height, readBlockId(height))
    }

    override fun nostrOutcome(eventId: String): String? = transaction {
        connection.prepareStatement("SELECT outcome FROM operator_nostr_events WHERE event_id=?").use {
            it.setString(1, eventId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun recordNostrOutcome(eventId: String, outcome: String): Boolean = transaction {
        connection.prepareStatement("INSERT INTO operator_nostr_events(event_id,outcome) VALUES(?,?) ON CONFLICT(event_id) DO NOTHING").use {
            it.setString(1, eventId)
            it.setString(2, outcome)
            it.executeUpdate() == 1
        }
    }

    override fun isAutomationPaused(): Boolean = transaction {
        connection.prepareStatement("SELECT value FROM operator_meta WHERE key='automationPaused'").use {
            it.executeQuery().use { rs -> check(rs.next()); rs.getBoolean(1) }
        }
    }

    override fun setAutomationPaused(paused: Boolean) = transaction {
        connection.prepareStatement("INSERT INTO operator_meta(key,value) VALUES('automationPaused',?) ON CONFLICT(key) DO UPDATE SET value=EXCLUDED.value").use {
            it.setBoolean(1, paused)
            it.executeUpdate()
        }
        Unit
    }

    override fun insertAction(action: ActionRecord) = transaction {
        connection.prepareStatement("INSERT INTO operator_actions VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)").use {
            bindAction(it, action)
            it.executeUpdate()
        }
        action.transaction.inputs.forEach { input ->
            connection.prepareStatement("INSERT INTO operator_action_inputs(action_id,box_id,active) VALUES(?,?,TRUE)").use {
                it.setString(1, action.id)
                it.setString(2, input.id)
                it.executeUpdate()
            }
        }
    }

    override fun updateAction(action: ActionRecord) = transaction {
        connection.prepareStatement(
            "UPDATE operator_actions SET type=?,state=?,payload=?,request_hash=?,state_version=?,expires_at=?,signed_bytes=?,signed_json=?,broadcast_id=?,error=?,created_at=?,updated_at=? WHERE id=?",
        ).use {
            bindAction(it, action, update = true)
            check(it.executeUpdate() == 1) { "unknown action ${action.id}" }
        }
        connection.prepareStatement("UPDATE operator_action_inputs SET active=? WHERE action_id=?").use {
            it.setBoolean(1, action.state !in terminalStates)
            it.setString(2, action.id)
            it.executeUpdate()
        }
        Unit
    }

    override fun findAction(id: String): ActionRecord? = transaction {
        connection.prepareStatement("SELECT * FROM operator_actions WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) readAction(rs) else null }
        }
    }

    override fun listActions(limit: Int, offset: Int): List<ActionRecord> = transaction {
        connection.prepareStatement("SELECT * FROM operator_actions ORDER BY created_at DESC,id LIMIT ? OFFSET ?").use {
            it.setInt(1, limit)
            it.setInt(2, offset)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) readAction(rs) else null }.toList() }
        }
    }

    override fun unsettledActions(): List<ActionRecord> = transaction {
        connection.prepareStatement("SELECT * FROM operator_actions WHERE state IN ('PREPARED','APPROVED','SIGNED','BROADCAST') ORDER BY created_at DESC,id").use {
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) readAction(rs) else null }.toList() }
        }
    }

    override fun conflictingActiveInputs(boxIds: Set<String>): Set<String> {
        if (boxIds.isEmpty()) return emptySet()
        return transaction {
            val placeholders = boxIds.joinToString(",") { "?" }
            connection.prepareStatement("SELECT box_id FROM operator_action_inputs WHERE active AND box_id IN ($placeholders)").use {
                boxIds.forEachIndexed { index, id -> it.setString(index + 1, id) }
                it.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toSet() }
            }
        }
    }

    override fun insertControlApproval(approval: ControlApproval) = transaction {
        connection.prepareStatement("INSERT INTO operator_control_approvals VALUES(?,?,?,?,?,?,?,?)").use {
            it.setString(1, approval.id)
            it.setString(2, approval.kind.name)
            it.setString(3, approval.requestHash)
            it.setInt(4, approval.stateVersion)
            it.setLong(5, approval.expiresAt)
            it.setBoolean(6, approval.executed)
            it.setBoolean(7, approval.cancelled)
            it.setLong(8, approval.createdAt)
            it.executeUpdate()
        }
        Unit
    }

    override fun findControlApproval(id: String): ControlApproval? = transaction {
        connection.prepareStatement("SELECT * FROM operator_control_approvals WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs ->
                if (rs.next()) ControlApproval(
                    rs.getString("id"), ControlApprovalKind.valueOf(rs.getString("kind")), rs.getString("request_hash"),
                    rs.getInt("state_version"), rs.getLong("expires_at"), rs.getBoolean("executed"), rs.getBoolean("cancelled"), rs.getLong("created_at"),
                ) else null
            }
        }
    }

    override fun updateControlApproval(approval: ControlApproval) = transaction {
        connection.prepareStatement("UPDATE operator_control_approvals SET executed=?,cancelled=? WHERE id=?").use {
            it.setBoolean(1, approval.executed)
            it.setBoolean(2, approval.cancelled)
            it.setString(3, approval.id)
            check(it.executeUpdate() == 1) { "unknown control approval" }
        }
        Unit
    }

    override fun recordAudit(record: AuditRecord) = transaction {
        connection.prepareStatement("INSERT INTO operator_audit(actor,tool,arguments,result,success,recorded_at) VALUES(?,?,?,?,?,?)").use {
            it.setString(1, record.actor)
            it.setString(2, record.tool)
            it.setString(3, record.arguments)
            it.setString(4, record.result)
            it.setBoolean(5, record.success)
            it.setLong(6, record.recordedAt)
            it.executeUpdate()
        }
        Unit
    }

    override fun recentAudit(limit: Int): List<AuditRecord> = transaction {
        connection.prepareStatement("SELECT * FROM operator_audit ORDER BY sequence DESC LIMIT ?").use {
            it.setInt(1, limit)
            it.executeQuery().use { rs ->
                generateSequence {
                    if (rs.next()) AuditRecord(rs.getLong("sequence"), rs.getString("actor"), rs.getString("tool"), rs.getString("arguments"), rs.getString("result"), rs.getBoolean("success"), rs.getLong("recorded_at")) else null
                }.toList()
            }
        }
    }

    override fun close() = connection.close()

    private fun readBlockId(height: Int): String? =
        connection.prepareStatement("SELECT block_id FROM operator_chain_blocks WHERE height=?").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }

    private fun upsertCursor(height: Int, headerId: String?) {
        connection.prepareStatement("INSERT INTO operator_chain_cursor(id,height,header_id) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET height=EXCLUDED.height,header_id=EXCLUDED.header_id").use {
            it.setInt(1, height)
            it.setString(2, headerId)
            it.executeUpdate()
        }
    }

    private fun upsertSnapshot(height: Int, snapshot: RosenIndexerSnapshot) {
        require(snapshot.lastHeight == height) { "snapshot height does not match block" }
        connection.prepareStatement("INSERT INTO operator_snapshots(height,payload) VALUES(?,?) ON CONFLICT(height) DO UPDATE SET payload=EXCLUDED.payload").use {
            it.setInt(1, height)
            it.setString(2, OperatorStateCodec.encodeSnapshot(snapshot))
            it.executeUpdate()
        }
    }

    private fun bindAction(statement: PreparedStatement, action: ActionRecord, update: Boolean = false) {
        var index = 1
        if (!update) statement.setString(index++, action.id)
        statement.setString(index++, action.type.name)
        statement.setString(index++, action.state.name)
        statement.setString(index++, OperatorStateCodec.encodeTransaction(action.transaction))
        statement.setString(index++, action.requestHash)
        statement.setInt(index++, action.stateVersion)
        statement.setLong(index++, action.expiresAt)
        statement.setString(index++, action.signedBytes)
        statement.setString(index++, action.signedJson)
        statement.setString(index++, action.broadcastId)
        statement.setString(index++, action.error)
        statement.setLong(index++, action.createdAt)
        statement.setLong(index++, action.updatedAt)
        if (update) statement.setString(index, action.id)
    }

    private fun readAction(rs: ResultSet) = ActionRecord(
        id = rs.getString("id"),
        type = OperatorActionType.valueOf(rs.getString("type")),
        state = OutboxState.valueOf(rs.getString("state")),
        transaction = OperatorStateCodec.decodeTransaction(rs.getString("payload")),
        requestHash = rs.getString("request_hash"),
        stateVersion = rs.getInt("state_version"),
        expiresAt = rs.getLong("expires_at"),
        signedBytes = rs.getString("signed_bytes"),
        signedJson = rs.getString("signed_json"),
        broadcastId = rs.getString("broadcast_id"),
        error = rs.getString("error"),
        createdAt = rs.getLong("created_at"),
        updatedAt = rs.getLong("updated_at"),
    )

    private fun <T> transaction(block: () -> T): T = synchronized(connection) {
        try {
            val result = block()
            connection.commit()
            result
        } catch (error: Throwable) {
            connection.rollback()
            throw error
        }
    }

    private companion object {
        val terminalStates = setOf(OutboxState.CONFIRMED, OutboxState.FAILED, OutboxState.REORGED, OutboxState.CANCELLED)
    }
}
