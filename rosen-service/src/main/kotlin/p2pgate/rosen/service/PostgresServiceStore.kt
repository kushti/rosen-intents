package p2pgate.rosen.service

import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Properties
import kotlinx.serialization.json.Json
import p2pgate.rosen.offchain.ChainBlock
import p2pgate.rosen.offchain.ChainTransaction
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.RosenIndexerSnapshot
import p2pgate.rosen.offchain.RosenStateCodec
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.RosenCatalog

class PostgresServiceStore(jdbcUrl: String, properties: Properties = Properties()) : ServiceStore {
    private val connection = DriverManager.getConnection(jdbcUrl, properties).apply { autoCommit = false }

    init {
        transaction {
            connection.createStatement().use { statement ->
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_chain_cursor(id INTEGER PRIMARY KEY, height INTEGER NOT NULL, header_id TEXT)")
                statement.executeUpdate("INSERT INTO service_chain_cursor(id,height) VALUES(1,-1) ON CONFLICT(id) DO NOTHING")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_chain_blocks(height INTEGER PRIMARY KEY, block_id TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_chain_transactions(height INTEGER NOT NULL, position INTEGER NOT NULL, tx_id TEXT NOT NULL UNIQUE, payload TEXT NOT NULL, PRIMARY KEY(height,position))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_snapshots(height INTEGER PRIMARY KEY, payload TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_quotes(id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_deals(id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_nonces(vault_id TEXT NOT NULL, nonce BIGINT NOT NULL, deal_id TEXT NOT NULL, PRIMARY KEY(vault_id,nonce))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_requests(identity TEXT NOT NULL, sender TEXT NOT NULL, request_id TEXT NOT NULL, operation TEXT NOT NULL, body_hash TEXT NOT NULL, response TEXT NOT NULL, PRIMARY KEY(identity,sender,request_id))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_operator_catalogs(pool_id TEXT NOT NULL, operator_index INTEGER NOT NULL, expires_at BIGINT NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(pool_id,operator_index))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_nostr_events(event_id TEXT PRIMARY KEY, outcome TEXT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_predeal_stamps(deal_id TEXT NOT NULL, operator_index INTEGER NOT NULL, event_id TEXT NOT NULL UNIQUE, payload TEXT NOT NULL, PRIMARY KEY(deal_id,operator_index))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_payment_stamps(deal_id TEXT NOT NULL, report_kind INTEGER NOT NULL, event_digest TEXT NOT NULL, report_height BIGINT NOT NULL, operator_index INTEGER NOT NULL, event_id TEXT NOT NULL UNIQUE, payload TEXT NOT NULL, PRIMARY KEY(deal_id,report_kind,event_digest,report_height,operator_index))")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_actions(id TEXT PRIMARY KEY, deal_id TEXT NOT NULL, type TEXT NOT NULL, report_kind INTEGER, paid_digest TEXT, state TEXT NOT NULL, payload TEXT NOT NULL, request_hash TEXT NOT NULL, state_version INTEGER NOT NULL, signed_bytes TEXT, signed_json TEXT, broadcast_id TEXT, error TEXT, created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_action_inputs(action_id TEXT NOT NULL, box_id TEXT NOT NULL, active BOOLEAN NOT NULL, PRIMARY KEY(action_id,box_id))")
                statement.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS service_active_input_unique ON service_action_inputs(box_id) WHERE active")
                statement.executeUpdate("CREATE TABLE IF NOT EXISTS service_audit(sequence BIGSERIAL PRIMARY KEY, actor TEXT NOT NULL, operation TEXT NOT NULL, result TEXT NOT NULL, success BOOLEAN NOT NULL, recorded_at BIGINT NOT NULL)")
            }
        }
    }

    override fun putQuote(quote: QuoteRecord) = transaction {
        connection.prepareStatement("INSERT INTO service_quotes(id,payload) VALUES(?,?)").use {
            it.setString(1, quote.option.quoteId)
            it.setString(2, json.encodeToString(QuoteRecord.serializer(), quote))
            it.executeUpdate()
        }
        Unit
    }

    override fun quote(quoteId: String): QuoteRecord? = transaction {
        connection.prepareStatement("SELECT payload FROM service_quotes WHERE id=?").use {
            it.setString(1, quoteId)
            it.executeQuery().use { rs -> if (rs.next()) json.decodeFromString(QuoteRecord.serializer(), rs.getString(1)) else null }
        }
    }

    override fun putDeal(deal: DealRecord) = transaction {
        connection.prepareStatement("INSERT INTO service_deals(id,payload) VALUES(?,?) ON CONFLICT(id) DO UPDATE SET payload=EXCLUDED.payload").use {
            it.setString(1, deal.dealId)
            it.setString(2, json.encodeToString(DealRecord.serializer(), deal))
            it.executeUpdate()
        }
        Unit
    }

    override fun putDealWithNonce(deal: DealRecord, vaultId: String, nonce: Long): NonceReservation = transaction {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?),hashtext(?))").use {
            it.setString(1, vaultId)
            it.setString(2, nonce.toString())
            it.executeQuery().use { rs -> check(rs.next()) }
        }
        val existing = nonceDeal(vaultId, nonce)
        when {
            existing == deal.dealId && this.deal(deal.dealId) == deal -> NonceReservation.ALREADY_RESERVED
            existing != null -> NonceReservation.CONFLICT
            else -> {
                connection.prepareStatement("INSERT INTO service_nonces(vault_id,nonce,deal_id) VALUES(?,?,?)").use {
                    it.setString(1, vaultId)
                    it.setLong(2, nonce)
                    it.setString(3, deal.dealId)
                    it.executeUpdate()
                }
                connection.prepareStatement("INSERT INTO service_deals(id,payload) VALUES(?,?)").use {
                    it.setString(1, deal.dealId)
                    it.setString(2, json.encodeToString(DealRecord.serializer(), deal))
                    it.executeUpdate()
                }
                NonceReservation.RESERVED
            }
        }
    }

    override fun deal(dealId: String): DealRecord? = transaction {
        connection.prepareStatement("SELECT payload FROM service_deals WHERE id=?").use {
            it.setString(1, dealId)
            it.executeQuery().use { rs -> if (rs.next()) json.decodeFromString(DealRecord.serializer(), rs.getString(1)) else null }
        }
    }

    override fun listDeals(): List<DealRecord> = transaction {
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT payload FROM service_deals ORDER BY id").use { rs ->
                generateSequence { if (rs.next()) json.decodeFromString(DealRecord.serializer(), rs.getString(1)) else null }.toList()
            }
        }
    }

    override fun reserveNonce(vaultId: String, nonce: Long, dealId: String): NonceReservation = transaction {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?),hashtext(?))").use {
            it.setString(1, vaultId)
            it.setString(2, nonce.toString())
            it.executeQuery().use { rs -> check(rs.next()) }
        }
        val existing = nonceDeal(vaultId, nonce)
        when {
            existing == dealId -> NonceReservation.ALREADY_RESERVED
            existing != null -> NonceReservation.CONFLICT
            else -> {
                connection.prepareStatement("INSERT INTO service_nonces(vault_id,nonce,deal_id) VALUES(?,?,?)").use {
                    it.setString(1, vaultId)
                    it.setLong(2, nonce)
                    it.setString(3, dealId)
                    it.executeUpdate()
                }
                NonceReservation.RESERVED
            }
        }
    }

    override fun nonceDeal(vaultId: String, nonce: Long): String? = transaction {
        connection.prepareStatement("SELECT deal_id FROM service_nonces WHERE vault_id=? AND nonce=?").use {
            it.setString(1, vaultId)
            it.setLong(2, nonce)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun request(identity: String, sender: String, requestId: String): StoredRequest? = transaction {
        connection.prepareStatement("SELECT * FROM service_requests WHERE identity=? AND sender=? AND request_id=?").use {
            it.setString(1, identity)
            it.setString(2, sender)
            it.setString(3, requestId)
            it.executeQuery().use { rs -> if (rs.next()) readRequest(rs) else null }
        }
    }

    override fun recordRequest(request: StoredRequest) = transaction {
        connection.prepareStatement("INSERT INTO service_requests(identity,sender,request_id,operation,body_hash,response) VALUES(?,?,?,?,?,?)").use {
            it.setString(1, request.identity)
            it.setString(2, request.sender)
            it.setString(3, request.requestId)
            it.setString(4, request.operation)
            it.setString(5, request.bodyHash)
            it.setString(6, json.encodeToString(ProtocolEnvelope.serializer(), request.response))
            check(it.executeUpdate() == 1) { "request id already exists" }
        }
        Unit
    }

    override fun upsertOperatorCatalog(catalog: OperatorCatalogRecord) = transaction {
        connection.prepareStatement("INSERT INTO service_operator_catalogs(pool_id,operator_index,expires_at,payload) VALUES(?,?,?,?) ON CONFLICT(pool_id,operator_index) DO UPDATE SET expires_at=EXCLUDED.expires_at,payload=EXCLUDED.payload").use {
            it.setString(1, catalog.poolId)
            it.setInt(2, catalog.operatorIndex)
            it.setLong(3, catalog.catalog.expiresAt.toLong())
            it.setString(4, json.encodeToString(RosenCatalog.serializer(), catalog.catalog))
            it.executeUpdate()
        }
        Unit
    }

    override fun operatorCatalog(poolId: String, operatorIndex: Int, now: Long): OperatorCatalogRecord? = transaction {
        connection.prepareStatement("SELECT payload FROM service_operator_catalogs WHERE pool_id=? AND operator_index=? AND expires_at>?").use {
            it.setString(1, poolId)
            it.setInt(2, operatorIndex)
            it.setLong(3, now)
            it.executeQuery().use { rs ->
                if (rs.next()) OperatorCatalogRecord(poolId, operatorIndex, json.decodeFromString(RosenCatalog.serializer(), rs.getString(1))) else null
            }
        }
    }

    override fun operatorCatalogCount(now: Long): Int = transaction {
        connection.prepareStatement("SELECT COUNT(*) FROM service_operator_catalogs WHERE expires_at>?").use {
            it.setLong(1, now)
            it.executeQuery().use { rs -> check(rs.next()); rs.getInt(1) }
        }
    }

    override fun nostrOutcome(eventId: String): String? = transaction {
        connection.prepareStatement("SELECT outcome FROM service_nostr_events WHERE event_id=?").use {
            it.setString(1, eventId)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun recordNostrOutcome(eventId: String, outcome: String): Boolean = transaction {
        connection.prepareStatement("INSERT INTO service_nostr_events(event_id,outcome) VALUES(?,?) ON CONFLICT(event_id) DO NOTHING").use {
            it.setString(1, eventId)
            it.setString(2, outcome)
            it.executeUpdate() == 1
        }
    }

    override fun recordPreDealStamp(record: PreDealStampRecord): Boolean = transaction {
        connection.prepareStatement("INSERT INTO service_predeal_stamps(deal_id,operator_index,event_id,payload) VALUES(?,?,?,?) ON CONFLICT DO NOTHING").use {
            it.setString(1, record.stamp.dealId)
            it.setInt(2, record.stamp.operatorIndex)
            it.setString(3, record.eventId)
            it.setString(4, json.encodeToString(PreDealStamp.serializer(), record.stamp))
            it.executeUpdate() == 1
        }
    }

    override fun preDealStamps(dealId: String): List<PreDealStampRecord> = transaction {
        connection.prepareStatement("SELECT event_id,payload FROM service_predeal_stamps WHERE deal_id=? ORDER BY operator_index").use {
            it.setString(1, dealId)
            it.executeQuery().use { rs ->
                generateSequence {
                    if (rs.next()) PreDealStampRecord(rs.getString(1), json.decodeFromString(PreDealStamp.serializer(), rs.getString(2))) else null
                }.toList()
            }
        }
    }

    override fun recordPaymentStamp(record: PaymentStampRecord): Boolean = transaction {
        connection.prepareStatement("INSERT INTO service_payment_stamps(deal_id,report_kind,event_digest,report_height,operator_index,event_id,payload) VALUES(?,?,?,?,?,?,?) ON CONFLICT DO NOTHING").use {
            val stamp = record.stamp
            it.setString(1, stamp.dealId)
            it.setInt(2, stamp.reportKind)
            it.setString(3, stamp.eventDigest)
            it.setLong(4, stamp.reportHeight.toLong())
            it.setInt(5, stamp.operatorIndex)
            it.setString(6, record.eventId)
            it.setString(7, json.encodeToString(PaymentStamp.serializer(), stamp))
            it.executeUpdate() == 1
        }
    }

    override fun paymentStamps(dealId: String, reportKind: Int?, eventDigest: String?, reportHeight: Long?): List<PaymentStampRecord> = transaction {
        val sql = StringBuilder("SELECT event_id,payload FROM service_payment_stamps WHERE deal_id=?")
        if (reportKind != null) sql.append(" AND report_kind=?")
        if (eventDigest != null) sql.append(" AND event_digest=?")
        if (reportHeight != null) sql.append(" AND report_height=?")
        sql.append(" ORDER BY operator_index")
        connection.prepareStatement(sql.toString()).use {
            var index = 1
            it.setString(index++, dealId)
            reportKind?.let { value -> it.setInt(index++, value) }
            eventDigest?.let { value -> it.setString(index++, value) }
            reportHeight?.let { value -> it.setLong(index++, value) }
            it.executeQuery().use { rs ->
                generateSequence {
                    if (rs.next()) PaymentStampRecord(rs.getString(1), json.decodeFromString(PaymentStamp.serializer(), rs.getString(2))) else null
                }.toList()
            }
        }
    }

    override fun insertAction(action: ServiceActionRecord) = transaction {
        connection.prepareStatement("INSERT INTO service_actions VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)").use {
            bindAction(it, action)
            it.executeUpdate()
        }
        action.transaction.inputs.forEach { input ->
            connection.prepareStatement("INSERT INTO service_action_inputs(action_id,box_id,active) VALUES(?,?,TRUE)").use {
                it.setString(1, action.id)
                it.setString(2, input.id)
                it.executeUpdate()
            }
        }
        Unit
    }

    override fun updateAction(action: ServiceActionRecord) = transaction {
        connection.prepareStatement("UPDATE service_actions SET deal_id=?,type=?,report_kind=?,paid_digest=?,state=?,payload=?,request_hash=?,state_version=?,signed_bytes=?,signed_json=?,broadcast_id=?,error=?,created_at=?,updated_at=? WHERE id=?").use {
            bindAction(it, action, update = true)
            check(it.executeUpdate() == 1) { "unknown action" }
        }
        connection.prepareStatement("UPDATE service_action_inputs SET active=? WHERE action_id=?").use {
            it.setBoolean(1, action.state !in terminalStates)
            it.setString(2, action.id)
            it.executeUpdate()
        }
        Unit
    }

    override fun action(id: String): ServiceActionRecord? = transaction {
        connection.prepareStatement("SELECT * FROM service_actions WHERE id=?").use {
            it.setString(1, id)
            it.executeQuery().use { rs -> if (rs.next()) readAction(rs) else null }
        }
    }

    override fun actions(dealId: String?): List<ServiceActionRecord> = transaction {
        val sql = "SELECT * FROM service_actions" + (if (dealId != null) " WHERE deal_id=?" else "") + " ORDER BY created_at DESC,id"
        connection.prepareStatement(sql).use {
            if (dealId != null) it.setString(1, dealId)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) readAction(rs) else null }.toList() }
        }
    }

    override fun conflictingActiveInputs(boxIds: Set<String>): Set<String> {
        if (boxIds.isEmpty()) return emptySet()
        return transaction {
            val placeholders = boxIds.joinToString(",") { "?" }
            connection.prepareStatement("SELECT box_id FROM service_action_inputs WHERE active AND box_id IN ($placeholders)").use {
                boxIds.forEachIndexed { index, id -> it.setString(index + 1, id) }
                it.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toSet() }
            }
        }
    }

    override fun recordAudit(record: ServiceAuditRecord) = transaction {
        connection.prepareStatement("INSERT INTO service_audit(actor,operation,result,success,recorded_at) VALUES(?,?,?,?,?)").use {
            it.setString(1, record.actor)
            it.setString(2, record.operation)
            it.setString(3, record.result)
            it.setBoolean(4, record.success)
            it.setLong(5, record.recordedAt)
            it.executeUpdate()
        }
        Unit
    }

    override fun recentAudit(limit: Int): List<ServiceAuditRecord> = transaction {
        connection.prepareStatement("SELECT * FROM service_audit ORDER BY sequence DESC LIMIT ?").use {
            it.setInt(1, limit)
            it.executeQuery().use { rs ->
                generateSequence {
                    if (rs.next()) ServiceAuditRecord(rs.getString("actor"), rs.getString("operation"), rs.getString("result"), rs.getBoolean("success"), rs.getLong("recorded_at")) else null
                }.toList()
            }
        }
    }

    override fun cursorHeight(): Int = transaction {
        connection.createStatement().use {
            it.executeQuery("SELECT height FROM service_chain_cursor WHERE id=1").use { rs -> check(rs.next()); rs.getInt(1) }
        }
    }

    override fun cursorHeaderId(): String? = transaction {
        connection.createStatement().use {
            it.executeQuery("SELECT header_id FROM service_chain_cursor WHERE id=1").use { rs -> check(rs.next()); rs.getString(1) }
        }
    }

    override fun blockIdAt(height: Int): String? = transaction {
        connection.prepareStatement("SELECT block_id FROM service_chain_blocks WHERE height=?").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    @Synchronized
    override fun recordBlock(block: ChainBlock, snapshot: RosenIndexerSnapshot?) = transaction {
        connection.prepareStatement("DELETE FROM service_chain_transactions WHERE height=?").use {
            it.setInt(1, block.height)
            it.executeUpdate()
        }
        block.transactions.forEachIndexed { position, transaction ->
            connection.prepareStatement("INSERT INTO service_chain_transactions(height,position,tx_id,payload) VALUES(?,?,?,?)").use {
                it.setInt(1, block.height)
                it.setInt(2, position)
                it.setString(3, transaction.id)
                it.setString(4, RosenStateCodec.encodeTransaction(transaction))
                it.executeUpdate()
            }
        }
        upsertCursor(block.height, block.id)
        connection.prepareStatement("INSERT INTO service_chain_blocks(height,block_id) VALUES(?,?) ON CONFLICT(height) DO UPDATE SET block_id=EXCLUDED.block_id").use {
            it.setInt(1, block.height)
            it.setString(2, block.id)
            it.executeUpdate()
        }
        if (snapshot != null) upsertSnapshot(block.height, snapshot)
        Unit
    }

    override fun latestSnapshot(): RosenIndexerSnapshot? = transaction {
        connection.createStatement().use {
            it.executeQuery("SELECT payload FROM service_snapshots ORDER BY height DESC LIMIT 1").use { rs ->
                if (rs.next()) RosenStateCodec.decodeSnapshot(rs.getString(1)) else null
            }
        }
    }

    override fun snapshotAtOrBefore(height: Int): RosenIndexerSnapshot? = transaction {
        connection.prepareStatement("SELECT payload FROM service_snapshots WHERE height<=? ORDER BY height DESC LIMIT 1").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> if (rs.next()) RosenStateCodec.decodeSnapshot(rs.getString(1)) else null }
        }
    }

    override fun journalAfter(height: Int): List<ChainTransaction> = transaction {
        connection.prepareStatement("SELECT payload FROM service_chain_transactions WHERE height>? ORDER BY height,position").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) RosenStateCodec.decodeTransaction(rs.getString(1)) else null }.toList() }
        }
    }

    @Synchronized
    override fun rollbackTo(height: Int, snapshot: RosenIndexerSnapshot) = transaction {
        // Before the journal rows go: if this is interrupted, the repeated rollback still finds the removed transactions.
        reopenRolledBackActions(transactionIdsAfter(height))
        connection.prepareStatement("DELETE FROM service_chain_transactions WHERE height>?").use { it.setInt(1, height); it.executeUpdate() }
        connection.prepareStatement("DELETE FROM service_snapshots WHERE height>?").use { it.setInt(1, height); it.executeUpdate() }
        connection.prepareStatement("DELETE FROM service_chain_blocks WHERE height>?").use { it.setInt(1, height); it.executeUpdate() }
        upsertSnapshot(height, snapshot)
        upsertCursor(height, readBlockId(height))
    }

    override fun close() = connection.close()

    private fun readRequest(rs: ResultSet) = StoredRequest(
        rs.getString("identity"), rs.getString("sender"), rs.getString("request_id"), rs.getString("operation"), rs.getString("body_hash"),
        json.decodeFromString(ProtocolEnvelope.serializer(), rs.getString("response")),
    )

    private fun bindAction(statement: PreparedStatement, action: ServiceActionRecord, update: Boolean = false) {
        var index = 1
        if (!update) statement.setString(index++, action.id)
        statement.setString(index++, action.dealId)
        statement.setString(index++, action.type.name)
        statement.setObject(index++, action.reportKind)
        statement.setString(index++, action.paidDigest)
        statement.setString(index++, action.state.name)
        statement.setString(index++, RosenStateCodec.encodeTransaction(action.transaction))
        statement.setString(index++, action.requestHash)
        statement.setInt(index++, action.stateVersion)
        statement.setString(index++, action.signedBytes)
        statement.setString(index++, action.signedJson)
        statement.setString(index++, action.broadcastId)
        statement.setString(index++, action.error)
        statement.setLong(index++, action.createdAt)
        statement.setLong(index++, action.updatedAt)
        if (update) statement.setString(index, action.id)
    }

    private fun readAction(rs: ResultSet) = ServiceActionRecord(
        id = rs.getString("id"),
        dealId = rs.getString("deal_id"),
        type = ServiceActionType.valueOf(rs.getString("type")),
        reportKind = rs.getObject("report_kind")?.let { (it as Number).toInt() },
        paidDigest = rs.getString("paid_digest"),
        state = ServiceOutboxState.valueOf(rs.getString("state")),
        transaction = RosenStateCodec.decodeTransaction(rs.getString("payload")),
        requestHash = rs.getString("request_hash"),
        stateVersion = rs.getInt("state_version"),
        signedBytes = rs.getString("signed_bytes"),
        signedJson = rs.getString("signed_json"),
        broadcastId = rs.getString("broadcast_id"),
        error = rs.getString("error"),
        createdAt = rs.getLong("created_at"),
        updatedAt = rs.getLong("updated_at"),
    )

    private fun transactionIdsAfter(height: Int): Set<String> =
        connection.prepareStatement("SELECT tx_id FROM service_chain_transactions WHERE height>?").use {
            it.setInt(1, height)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) rs.getString(1) else null }.toSet() }
        }

    private fun readBlockId(height: Int): String? = connection.prepareStatement("SELECT block_id FROM service_chain_blocks WHERE height=?").use {
        it.setInt(1, height)
        it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
    }

    private fun upsertCursor(height: Int, headerId: String?) {
        connection.prepareStatement("INSERT INTO service_chain_cursor(id,height,header_id) VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET height=EXCLUDED.height,header_id=EXCLUDED.header_id").use {
            it.setInt(1, height)
            it.setString(2, headerId)
            it.executeUpdate()
        }
    }

    private fun upsertSnapshot(height: Int, snapshot: RosenIndexerSnapshot) {
        require(snapshot.lastHeight == height) { "snapshot height does not match block" }
        connection.prepareStatement("INSERT INTO service_snapshots(height,payload) VALUES(?,?) ON CONFLICT(height) DO UPDATE SET payload=EXCLUDED.payload").use {
            it.setInt(1, height)
            it.setString(2, RosenStateCodec.encodeSnapshot(snapshot))
            it.executeUpdate()
        }
    }

    private fun <T> transaction(block: () -> T): T = synchronized(connection) {
        try {
            val result = block()
            connection.commit()
            result
        } catch (t: Throwable) {
            connection.rollback()
            throw t
        }
    }

    private companion object {
        val json = Json
        val terminalStates = setOf(ServiceOutboxState.CONFIRMED, ServiceOutboxState.REORGED, ServiceOutboxState.CANCELLED)
    }
}
