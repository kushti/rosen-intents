package p2pgate.rosen.evidence

import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Properties
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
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
                // All payments of a bound watch, as JSON. NULL for unbound watches and for rows from before payment sets.
                it.executeUpdate("ALTER TABLE evidence_watches ADD COLUMN IF NOT EXISTS payments TEXT")
                // One row per locator or output key that a bound watch has reserved. The primary key is what
                // stops two watches from holding the same payment or the same one-time output. The holder
                // is a deal and a report kind: the two report kinds of one deal are two watches.
                it.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS evidence_claims(
                      chain_id TEXT NOT NULL, claim_kind TEXT NOT NULL, claim_key TEXT NOT NULL,
                      deal_id TEXT NOT NULL, report_kind INTEGER NOT NULL,
                      PRIMARY KEY(chain_id,claim_kind,claim_key)
                    )
                    """.trimIndent(),
                )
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

    override fun find(chainId: String, dealId: String, reportKind: Int): EvidenceWatch? = transaction { select(chainId, dealId, reportKind) }

    private fun select(chainId: String, dealId: String, reportKind: Int): EvidenceWatch? =
        connection.prepareStatement("SELECT * FROM evidence_watches WHERE chain_id=? AND deal_id=? AND report_kind=?").use {
            it.setString(1, chainId)
            it.setString(2, dealId)
            it.setInt(3, reportKind)
            it.executeQuery().use { rs -> if (rs.next()) read(rs) else null }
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

    override fun update(entry: EvidenceWatch) = transaction { write(entry) }

    private fun write(entry: EvidenceWatch) {
        connection.prepareStatement(
            """
            UPDATE evidence_watches SET encoded_terms=?,address=?,recipient_commitment=?,asset_id=?,amount=?,expires_at=?,
              min_confirmations=?,status=?,transaction_id=?,event_index=?,proof=?,inclusion_height=?,inclusion_block_hash=?,
              event_digest=?,reject_reason=?,payments=? WHERE chain_id=? AND deal_id=? AND report_kind=?
            """.trimIndent(),
        ).use {
            bind(it, entry, update = true)
            check(it.executeUpdate() == 1) { "unknown watch" }
        }
    }

    /**
     * One binding change at a time per database: bind, unbind and transition each
     * read the stored watch and write it under this lock, held to the end of the
     * transaction, so none of them can act on a row another one is changing.
     */
    private fun lockBindings() {
        connection.createStatement().use { it.executeQuery("SELECT pg_advisory_xact_lock(hashtext('evidence_watches_bind'))").use { rs -> check(rs.next()) } }
    }

    private fun setStatus(entry: EvidenceWatch, status: EvidenceWatchStatus) {
        connection.prepareStatement("UPDATE evidence_watches SET status=? WHERE chain_id=? AND deal_id=? AND report_kind=?").use {
            it.setString(1, status.name)
            it.setString(2, entry.chainId)
            it.setString(3, entry.dealId)
            it.setInt(4, entry.reportKind)
            check(it.executeUpdate() == 1) { "unknown watch" }
        }
    }

    override fun bind(entry: EvidenceWatch): EvidenceBindResult = transaction {
        lockBindings()
        val stored = select(entry.chainId, entry.dealId, entry.reportKind) ?: return@transaction EvidenceBindResult.AlreadyBound
        val digest = entry.eventDigest ?: return@transaction EvidenceBindResult.AlreadyBound
        if (stored.status == EvidenceWatchStatus.REJECTED || stored.status == EvidenceWatchStatus.REORGED || stored.status == EvidenceWatchStatus.EXPIRED) {
            return@transaction EvidenceBindResult.AlreadyBound
        }
        if (stored.eventDigest != null) {
            if (stored.eventDigest != digest) return@transaction EvidenceBindResult.AlreadyBound
            // Same digest: the stored payments stay; CONFIRMING may become SIGNED, SIGNED never changes.
            if (entry.status == EvidenceWatchStatus.SIGNED && stored.status == EvidenceWatchStatus.CONFIRMING) {
                setStatus(stored, EvidenceWatchStatus.SIGNED)
            }
            return@transaction EvidenceBindResult.Bound
        }
        val payments = entry.boundPayments()
        val me = Owner(entry.dealId, entry.reportKind)
        for (payment in payments) {
            val owner = locatorOwner(entry.chainId, payment.locator)
            if (owner != null && owner != me) return@transaction EvidenceBindResult.LocatorTaken
        }
        for (key in payments.flatMap { it.outputKeys.orEmpty() }) {
            val owner = claimOwner(entry.chainId, OUTPUT_KEY, key)
            if (owner != null && owner != me) return@transaction EvidenceBindResult.OutputKeyTaken
        }
        write(entry)
        payments.forEach { payment ->
            claim(entry, LOCATOR, locatorKey(payment.locator))
            if (payment.reservesOutputs) payment.outputKeys.orEmpty().forEach { claim(entry, OUTPUT_KEY, it) }
        }
        EvidenceBindResult.Bound
    }

    override fun unbind(entry: EvidenceWatch) = transaction {
        lockBindings()
        val stored = select(entry.chainId, entry.dealId, entry.reportKind)
        if (stored != null && stored.eventDigest != null && stored.eventDigest == entry.eventDigest && stored.status == EvidenceWatchStatus.CONFIRMING) {
            connection.prepareStatement("DELETE FROM evidence_claims WHERE chain_id=? AND deal_id=? AND report_kind=?").use {
                it.setString(1, entry.chainId)
                it.setString(2, entry.dealId)
                it.setInt(3, entry.reportKind)
                it.executeUpdate()
            }
            write(stored.unboundCopy())
        }
    }

    override fun transition(entry: EvidenceWatch, status: EvidenceWatchStatus): Boolean = transaction {
        require(status == EvidenceWatchStatus.REORGED || status == EvidenceWatchStatus.EXPIRED) { "not a final status" }
        lockBindings()
        val stored = select(entry.chainId, entry.dealId, entry.reportKind) ?: return@transaction false
        if (stored.eventDigest != entry.eventDigest) return@transaction false
        if (stored.status == EvidenceWatchStatus.REJECTED || stored.status == EvidenceWatchStatus.REORGED || stored.status == EvidenceWatchStatus.EXPIRED) {
            return@transaction false
        }
        if (status == EvidenceWatchStatus.EXPIRED && stored.status == EvidenceWatchStatus.SIGNED) return@transaction false
        setStatus(stored, status)
        true
    }

    override fun dealForLocator(chainId: String, locator: EventLocator): String? = transaction { locatorOwner(chainId, locator)?.dealId }

    /** Who holds a locator or an output key: a deal and a report kind. */
    private data class Owner(val dealId: String, val reportKind: Int)

    /** The watch holding [locator]: as a reserved payment of a set, or as the single locator of a watch row. */
    private fun locatorOwner(chainId: String, locator: EventLocator): Owner? =
        claimOwner(chainId, LOCATOR, locatorKey(locator))
            ?: connection.prepareStatement("SELECT deal_id,report_kind FROM evidence_watches WHERE chain_id=? AND transaction_id=? AND event_index=?").use {
                it.setString(1, chainId)
                it.setString(2, locator.transactionId)
                it.setLong(3, locator.eventIndex)
                it.executeQuery().use { rs -> if (rs.next()) Owner(rs.getString(1), rs.getInt(2)) else null }
            }

    private fun claimOwner(chainId: String, kind: String, key: String): Owner? =
        connection.prepareStatement("SELECT deal_id,report_kind FROM evidence_claims WHERE chain_id=? AND claim_kind=? AND claim_key=?").use {
            it.setString(1, chainId)
            it.setString(2, kind)
            it.setString(3, key)
            it.executeQuery().use { rs -> if (rs.next()) Owner(rs.getString(1), rs.getInt(2)) else null }
        }

    private fun claim(entry: EvidenceWatch, kind: String, key: String) {
        connection.prepareStatement("INSERT INTO evidence_claims VALUES(?,?,?,?,?) ON CONFLICT(chain_id,claim_kind,claim_key) DO NOTHING").use {
            it.setString(1, entry.chainId)
            it.setString(2, kind)
            it.setString(3, key)
            it.setString(4, entry.dealId)
            it.setInt(5, entry.reportKind)
            it.executeUpdate()
        }
        check(claimOwner(entry.chainId, kind, key) == Owner(entry.dealId, entry.reportKind)) { "evidence claim is held by another watch" }
    }

    private fun locatorKey(locator: EventLocator) = "${locator.transactionId}:${locator.eventIndex}"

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
            statement.setString(index++, encodePayments(entry.payments))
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
        payments = decodePayments(rs.getString("payments")),
    )

    private fun encodePayments(payments: List<EvidencePayment>): String? {
        if (payments.isEmpty()) return null
        return buildJsonArray {
            payments.forEach { payment ->
                add(
                    buildJsonObject {
                        put("transactionId", payment.locator.transactionId)
                        put("eventIndex", payment.locator.eventIndex)
                        put("proof", payment.proof)
                        put("inclusionHeight", payment.inclusionHeight)
                        put("inclusionBlockHash", payment.inclusionBlockHash)
                        payment.outputKeys?.let { keys -> put("outputKeys", JsonArray(keys.map { key -> JsonPrimitive(key) })) }
                        if (payment.reservesOutputs) put("reservesOutputs", true)
                    },
                )
            }
        }.toString()
    }

    private fun decodePayments(text: String?): List<EvidencePayment> {
        if (text == null) return emptyList()
        return Json.parseToJsonElement(text).jsonArray.map { element ->
            val item = element.jsonObject
            EvidencePayment(
                locator = EventLocator(item.getValue("transactionId").jsonPrimitive.content, item.getValue("eventIndex").jsonPrimitive.long),
                proof = (item["proof"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content,
                inclusionHeight = item.getValue("inclusionHeight").jsonPrimitive.long,
                inclusionBlockHash = item.getValue("inclusionBlockHash").jsonPrimitive.content,
                outputKeys = (item["outputKeys"] as? JsonArray)?.map { it.jsonPrimitive.content },
                reservesOutputs = (item["reservesOutputs"] as? JsonPrimitive)?.content == "true",
            )
        }
    }

    private companion object {
        const val LOCATOR = "locator"
        const val OUTPUT_KEY = "output_key"
    }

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
