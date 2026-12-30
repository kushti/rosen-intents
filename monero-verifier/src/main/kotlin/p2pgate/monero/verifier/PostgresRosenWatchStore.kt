package p2pgate.monero.verifier

import java.sql.DriverManager
import java.util.Properties

class PostgresRosenWatchStore(jdbcUrl: String, properties: Properties = Properties()) : RosenWatchStore, AutoCloseable {
    private val connection = DriverManager.getConnection(jdbcUrl, properties)

    init {
        connection.createStatement().use {
            it.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS rosen_watches (
                    deal_id TEXT PRIMARY KEY,
                    encoded_terms TEXT NOT NULL,
                    address TEXT NOT NULL,
                    report_kind INTEGER NOT NULL,
                    amount TEXT NOT NULL,
                    expires_at BIGINT NOT NULL,
                    min_confirmations INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    txid TEXT,
                    proof TEXT,
                    inclusion_height BIGINT,
                    inclusion_block_hash TEXT,
                    event_digest TEXT,
                    reject_reason TEXT
                )
                """.trimIndent(),
            )
        }
    }

    @Synchronized
    override fun register(entry: RosenWatchEntry): RosenWatchEntry {
        connection.prepareStatement("INSERT INTO rosen_watches VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(deal_id) DO NOTHING").use {
            bind(it, entry)
            it.executeUpdate()
        }
        val existing = find(entry.dealId) ?: error("failed to register watch")
        if (!existing.sameRegistration(entry)) throw RosenWatchConflict()
        return existing
    }

    override fun find(dealId: String): RosenWatchEntry? = synchronized(this) {
        connection.prepareStatement("SELECT * FROM rosen_watches WHERE deal_id=?").use {
            it.setString(1, dealId)
            it.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
        }
    }

    @Synchronized
    override fun update(entry: RosenWatchEntry) {
        connection.prepareStatement(
            """
            INSERT INTO rosen_watches VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(deal_id) DO UPDATE SET encoded_terms=EXCLUDED.encoded_terms, address=EXCLUDED.address,
              report_kind=EXCLUDED.report_kind, amount=EXCLUDED.amount, expires_at=EXCLUDED.expires_at,
              min_confirmations=EXCLUDED.min_confirmations, status=EXCLUDED.status, txid=EXCLUDED.txid,
              proof=EXCLUDED.proof, inclusion_height=EXCLUDED.inclusion_height,
              inclusion_block_hash=EXCLUDED.inclusion_block_hash, event_digest=EXCLUDED.event_digest,
              reject_reason=EXCLUDED.reject_reason
            """.trimIndent(),
        ).use {
            bind(it, entry)
            it.executeUpdate()
        }
    }

    /**
     * This legacy table holds one payment per watch and no output keys, so a
     * set of two or more is refused here. Operators run on the evidence store.
     */
    @Synchronized
    override fun bind(entry: RosenWatchEntry): RosenBindResult {
        val payments = entry.boundPayments()
        if (payments.size != 1) return RosenBindResult.Unsupported
        val stored = find(entry.dealId) ?: return RosenBindResult.AlreadyBound
        val digest = entry.eventDigest ?: return RosenBindResult.AlreadyBound
        if (stored.reportKind != entry.reportKind) return RosenBindResult.AlreadyBound
        if (stored.status == RosenWatchStatus.REORGED || stored.status == RosenWatchStatus.EXPIRED || stored.status == RosenWatchStatus.REJECTED) {
            return RosenBindResult.AlreadyBound
        }
        if (stored.eventDigest != null) {
            if (stored.eventDigest != digest) return RosenBindResult.AlreadyBound
            if (entry.status == RosenWatchStatus.SIGNED && stored.status == RosenWatchStatus.CONFIRMING) {
                update(stored.copy(status = RosenWatchStatus.SIGNED))
            }
            return RosenBindResult.Bound
        }
        val owner = dealForTxid(payments.single().txid)
        if (owner != null && owner != entry.dealId) return RosenBindResult.TxidTaken
        update(entry.copy(payments = emptyList()))
        return RosenBindResult.Bound
    }

    @Synchronized
    override fun unbind(entry: RosenWatchEntry) {
        val stored = find(entry.dealId) ?: return
        if (stored.reportKind != entry.reportKind) return
        if (stored.eventDigest == null || stored.eventDigest != entry.eventDigest || stored.status != RosenWatchStatus.CONFIRMING) return
        update(stored.unboundCopy())
    }

    @Synchronized
    override fun transition(entry: RosenWatchEntry, status: RosenWatchStatus): Boolean {
        require(status == RosenWatchStatus.REORGED || status == RosenWatchStatus.EXPIRED) { "not a final status" }
        val stored = find(entry.dealId) ?: return false
        if (stored.reportKind != entry.reportKind || stored.eventDigest != entry.eventDigest) return false
        if (stored.status == RosenWatchStatus.REORGED || stored.status == RosenWatchStatus.EXPIRED || stored.status == RosenWatchStatus.REJECTED) return false
        if (status == RosenWatchStatus.EXPIRED && stored.status == RosenWatchStatus.SIGNED) return false
        update(stored.copy(status = status))
        return true
    }

    override fun dealForTxid(txid: String): String? = synchronized(this) {
        connection.prepareStatement("SELECT deal_id FROM rosen_watches WHERE txid=?").use {
            it.setString(1, txid)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun byStatus(vararg statuses: RosenWatchStatus): List<RosenWatchEntry> = synchronized(this) {
        if (statuses.isEmpty()) return@synchronized emptyList()
        val placeholders = statuses.joinToString(",") { "?" }
        connection.prepareStatement("SELECT * FROM rosen_watches WHERE status IN ($placeholders)").use {
            statuses.forEachIndexed { index, status -> it.setString(index + 1, status.name) }
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) read(rs) else null }.toList() }
        }
    }

    private fun bind(statement: java.sql.PreparedStatement, entry: RosenWatchEntry) {
        statement.setString(1, entry.dealId)
        statement.setString(2, entry.encodedTerms.toHex())
        statement.setString(3, entry.address)
        statement.setInt(4, entry.reportKind)
        statement.setString(5, entry.amountPiconero.toString())
        statement.setLong(6, entry.expiresAt)
        statement.setInt(7, entry.minConfirmations)
        statement.setString(8, entry.status.name)
        statement.setString(9, entry.txid)
        statement.setString(10, entry.proof)
        if (entry.inclusionHeight == null) statement.setNull(11, java.sql.Types.BIGINT) else statement.setLong(11, entry.inclusionHeight)
        statement.setString(12, entry.inclusionBlockHash)
        statement.setString(13, entry.eventDigest)
        statement.setString(14, entry.rejectReason)
    }

    private fun read(rs: java.sql.ResultSet): RosenWatchEntry = RosenWatchEntry(
        dealId = rs.getString("deal_id"),
        encodedTerms = hexToBytes(rs.getString("encoded_terms")),
        address = rs.getString("address"),
        reportKind = rs.getInt("report_kind"),
        amountPiconero = rs.getString("amount").toULong(),
        expiresAt = rs.getLong("expires_at"),
        minConfirmations = rs.getInt("min_confirmations"),
        status = RosenWatchStatus.valueOf(rs.getString("status")),
        txid = rs.getString("txid"),
        proof = rs.getString("proof"),
        inclusionHeight = rs.getLong("inclusion_height").takeIf { !rs.wasNull() },
        inclusionBlockHash = rs.getString("inclusion_block_hash"),
        eventDigest = rs.getString("event_digest"),
        rejectReason = rs.getString("reject_reason"),
    )

    override fun close() = connection.close()
}
