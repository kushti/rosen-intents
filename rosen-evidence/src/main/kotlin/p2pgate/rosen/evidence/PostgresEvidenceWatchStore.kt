package p2pgate.rosen.evidence

import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Properties
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex

class PostgresEvidenceWatchStore(jdbcUrl: String, properties: Properties = Properties()) : EvidenceWatchStore, AutoCloseable {
    private val connection = DriverManager.getConnection(jdbcUrl, properties).apply { autoCommit = false }

    init {
        transaction {
            connection.createStatement().use {
                it.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS evidence_watches(
                      chain_id TEXT NOT NULL, deal_id TEXT NOT NULL, encoded_terms TEXT NOT NULL,
                      address TEXT NOT NULL, recipient_commitment TEXT NOT NULL, asset_id TEXT NOT NULL,
                      report_kind INTEGER NOT NULL, amount TEXT NOT NULL, expires_at BIGINT NOT NULL,
                      min_confirmations INTEGER NOT NULL, status TEXT NOT NULL, transaction_id TEXT,
                      event_index BIGINT NOT NULL DEFAULT 0, proof TEXT, inclusion_height BIGINT,
                      inclusion_block_hash TEXT, event_digest TEXT, reject_reason TEXT,
                      PRIMARY KEY(chain_id,deal_id,report_kind)
                    )
                    """.trimIndent(),
                )
                it.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS evidence_locator_unique ON evidence_watches(chain_id,transaction_id,event_index) WHERE transaction_id IS NOT NULL")
                migrateMoneroWatches()
            }
        }
    }

    override fun register(entry: EvidenceWatch): EvidenceWatch = transaction {
        connection.prepareStatement("INSERT INTO evidence_watches VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(chain_id,deal_id,report_kind) DO NOTHING").use {
            bind(it, entry)
            it.executeUpdate()
        }
        val existing = find(entry.chainId, entry.dealId, entry.reportKind) ?: error("failed to register watch")
        if (!existing.sameRegistration(entry)) throw EvidenceWatchConflict()
        existing
    }

    override fun find(chainId: String, dealId: String, reportKind: Int): EvidenceWatch? = transaction {
        connection.prepareStatement("SELECT * FROM evidence_watches WHERE chain_id=? AND deal_id=? AND report_kind=?").use {
            it.setString(1, chainId)
            it.setString(2, dealId)
            it.setInt(3, reportKind)
            it.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
        }
    }

    override fun findByDeal(dealId: String): List<EvidenceWatch> = transaction {
        connection.prepareStatement("SELECT * FROM evidence_watches WHERE deal_id=? ORDER BY chain_id,report_kind").use {
            it.setString(1, dealId)
            it.executeQuery().use { rs -> generateSequence { if (rs.next()) read(rs) else null }.toList() }
        }
    }

    override fun findByDigest(dealId: String, reportKind: Int?, eventDigest: String): EvidenceWatch? = transaction {
        val kindFilter = if (reportKind == null) "" else " AND report_kind=$reportKind"
        connection.prepareStatement("SELECT * FROM evidence_watches WHERE deal_id=? AND event_digest=?$kindFilter").use {
            it.setString(1, dealId)
            it.setString(2, eventDigest)
            it.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
        }
    }

    override fun update(entry: EvidenceWatch) = transaction {
        connection.prepareStatement(
            """
            UPDATE evidence_watches SET encoded_terms=?,address=?,recipient_commitment=?,asset_id=?,amount=?,expires_at=?,
              min_confirmations=?,status=?,transaction_id=?,event_index=?,proof=?,inclusion_height=?,inclusion_block_hash=?,
              event_digest=?,reject_reason=? WHERE chain_id=? AND deal_id=? AND report_kind=?
            """.trimIndent(),
        ).use {
            bind(it, entry, update = true)
            check(it.executeUpdate() == 1) { "unknown watch" }
        }
        Unit
    }

    override fun dealForLocator(chainId: String, locator: EventLocator): String? = transaction {
        connection.prepareStatement("SELECT deal_id FROM evidence_watches WHERE chain_id=? AND transaction_id=? AND event_index=?").use {
            it.setString(1, chainId)
            it.setString(2, locator.transactionId)
            it.setLong(3, locator.eventIndex)
            it.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
        }
    }

    override fun byStatus(chainId: String?, vararg statuses: EvidenceWatchStatus): List<EvidenceWatch> = transaction {
        val chainFilter = if (chainId == null) "" else " AND chain_id='$chainId'"
        val statusFilter = if (statuses.isEmpty()) "" else " AND status IN (${statuses.joinToString(",") { "'${it.name}'" }})"
        connection.createStatement().use {
            it.executeQuery("SELECT * FROM evidence_watches WHERE TRUE$chainFilter$statusFilter ORDER BY deal_id,chain_id,report_kind").use { rs ->
                generateSequence { if (rs.next()) read(rs) else null }.toList()
            }
        }
    }

    override fun close() = connection.close()

    private fun migrateMoneroWatches() {
        val exists = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT to_regclass('rosen_watches')").use { rs ->
                check(rs.next())
                rs.getString(1) != null
            }
        }
        if (!exists) return
        connection.createStatement().use {
            it.executeUpdate(
                """
                INSERT INTO evidence_watches
                SELECT 'monero',deal_id,encoded_terms,address,'','',report_kind,amount,expires_at,min_confirmations,status,
                  txid,0,proof,inclusion_height,inclusion_block_hash,event_digest,reject_reason FROM rosen_watches
                ON CONFLICT(chain_id,deal_id,report_kind) DO NOTHING
                """.trimIndent(),
            )
        }
    }

    private fun bind(statement: PreparedStatement, entry: EvidenceWatch, update: Boolean = false) {
        var index = 1
        if (!update) {
            statement.setString(index++, entry.chainId)
            statement.setString(index++, entry.dealId)
        }
        statement.setString(index++, entry.encodedTerms.toHex())
        statement.setString(index++, entry.address)
        statement.setString(index++, entry.recipientCommitment.toHex())
        statement.setString(index++, entry.assetId.toHex())
        if (!update) statement.setInt(index++, entry.reportKind)
        statement.setString(index++, entry.amount.toString())
        statement.setLong(index++, entry.expiresAt)
        statement.setInt(index++, entry.minConfirmations)
        statement.setString(index++, entry.status.name)
        statement.setString(index++, entry.locator?.transactionId)
        statement.setLong(index++, entry.locator?.eventIndex ?: 0)
        statement.setString(index++, entry.proof)
        if (entry.inclusionHeight == null) statement.setNull(index++, java.sql.Types.BIGINT) else statement.setLong(index++, entry.inclusionHeight)
        statement.setString(index++, entry.inclusionBlockHash)
        statement.setString(index++, entry.eventDigest)
        statement.setString(index++, entry.rejectReason)
        if (update) {
            statement.setString(index++, entry.chainId)
            statement.setString(index++, entry.dealId)
            statement.setInt(index, entry.reportKind)
        }
    }

    private fun read(rs: ResultSet) = EvidenceWatch(
        chainId = rs.getString("chain_id"),
        dealId = rs.getString("deal_id"),
        encodedTerms = rs.getString("encoded_terms").hexToBytes(),
        address = rs.getString("address"),
        recipientCommitment = rs.getString("recipient_commitment").hexToBytes(),
        assetId = rs.getString("asset_id").hexToBytes(),
        reportKind = rs.getInt("report_kind"),
        amount = rs.getString("amount").toULong(),
        expiresAt = rs.getLong("expires_at"),
        minConfirmations = rs.getInt("min_confirmations"),
        status = EvidenceWatchStatus.valueOf(rs.getString("status")),
        locator = rs.getString("transaction_id")?.let { EventLocator(it, rs.getLong("event_index")) },
        proof = rs.getString("proof"),
        inclusionHeight = rs.getLong("inclusion_height").takeIf { !rs.wasNull() },
        inclusionBlockHash = rs.getString("inclusion_block_hash"),
        eventDigest = rs.getString("event_digest"),
        rejectReason = rs.getString("reject_reason"),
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
}
