package p2pgate.rosen.offchain

import java.sql.DriverManager
import java.util.Properties

enum class ReservationResult { ACCEPTED, ALREADY_RESERVED, CONFLICT, EXPIRED }

/** Reserves vault nonces and payment txids idempotently to prevent conflicting operator signatures. */
interface SafetyStore {
    fun reserveNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult
    fun confirmNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray)
    fun reserveTxid(txid: String, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult

    /**
     * Reserves every txid of one payment set, or none of them. CONFLICT if any
     * is held by another deal, ALREADY_RESERVED if this deal holds them all.
     */
    fun reserveTxids(txids: List<String>, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult
}

/** Thread-safe in-memory reservation store for local and test use. */
class InMemorySafetyStore : SafetyStore {
    private data class Entry(val dealId: String, val expiresAt: Long, val confirmed: Boolean = false)
    private val nonces = mutableMapOf<String, Entry>()
    private val txids = mutableMapOf<String, Entry>()

    @Synchronized
    override fun reserveNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(nonce >= 0)
        return reserve(nonces, "${vaultId.toHex()}:$nonce", dealId, expiresAt, now)
    }

    @Synchronized
    override fun confirmNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray) {
        val key = "${vaultId.toHex()}:$nonce"
        val existing = nonces[key]
        check(existing != null && existing.dealId == dealId.toHex()) { "commit does not match nonce reservation" }
        nonces[key] = existing.copy(confirmed = true, expiresAt = Long.MAX_VALUE)
    }

    @Synchronized
    override fun reserveTxid(txid: String, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(txid.length == 64)
        return reserve(txids, txid.lowercase(), dealId, expiresAt, now)
    }

    @Synchronized
    override fun reserveTxids(txids: List<String>, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(txids.isNotEmpty() && txids.all { it.length == 64 })
        val keys = txids.map { it.lowercase() }.distinct()
        require(keys.size == txids.size) { "duplicate txid in payment set" }
        if (expiresAt <= now) return ReservationResult.EXPIRED
        val id = dealId.toHex()
        val live = keys.associateWith { key -> this.txids[key]?.takeUnless { !it.confirmed && it.expiresAt <= now } }
        if (live.values.any { it != null && it.dealId != id }) return ReservationResult.CONFLICT
        if (live.values.all { it != null }) return ReservationResult.ALREADY_RESERVED
        live.forEach { (key, existing) -> if (existing == null) this.txids[key] = Entry(id, expiresAt) }
        return ReservationResult.ACCEPTED
    }

    private fun reserve(store: MutableMap<String, Entry>, key: String, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        if (expiresAt <= now) return ReservationResult.EXPIRED
        val id = dealId.toHex()
        val existing = store[key]
        if (existing != null && !existing.confirmed && existing.expiresAt <= now) {
            store.remove(key)
        } else if (existing != null) {
            return if (existing.dealId == id) ReservationResult.ALREADY_RESERVED else ReservationResult.CONFLICT
        }
        store[key] = Entry(id, expiresAt)
        return ReservationResult.ACCEPTED
    }
}

/** PostgreSQL-backed reservation store with transactional confirmation and recovery semantics. */
class PostgresSafetyStore(private val jdbcUrl: String, private val properties: Properties = Properties()) : SafetyStore, AutoCloseable {
    private val connection = DriverManager.getConnection(jdbcUrl, properties).apply { autoCommit = false }

    init {
        connection.createStatement().use {
            it.executeUpdate(
                """
                CREATE TABLE IF NOT EXISTS rosen_reservations (
                    kind TEXT NOT NULL,
                    object_key TEXT NOT NULL,
                    deal_id TEXT NOT NULL,
                    expires_at BIGINT NOT NULL,
                    confirmed BOOLEAN NOT NULL DEFAULT FALSE,
                    PRIMARY KEY (kind, object_key)
                )
                """.trimIndent(),
            )
        }
        connection.commit()
    }

    override fun reserveNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(nonce >= 0)
        return reserve("nonce", "${vaultId.toHex()}:$nonce", dealId, expiresAt, now)
    }

    override fun confirmNonce(vaultId: ByteArray, nonce: Long, dealId: ByteArray) {
        transaction {
            val key = "${vaultId.toHex()}:$nonce"
            lock("nonce", key)
            val existing = read("nonce", key)
            check(existing != null && existing.dealId == dealId.toHex()) { "commit does not match nonce reservation" }
            update("nonce", key, existing.dealId, Long.MAX_VALUE, true)
        }
    }

    override fun reserveTxid(txid: String, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(txid.length == 64)
        return reserve("txid", txid.lowercase(), dealId, expiresAt, now)
    }

    override fun reserveTxids(txids: List<String>, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        require(txids.isNotEmpty() && txids.all { it.length == 64 })
        // Sorted, so two operators' processes always take the row locks in the same order.
        val keys = txids.map { it.lowercase() }.distinct().sorted()
        require(keys.size == txids.size) { "duplicate txid in payment set" }
        if (expiresAt <= now) return ReservationResult.EXPIRED
        val id = dealId.toHex()
        return transaction {
            val live = keys.associateWith { key ->
                lock("txid", key)
                read("txid", key)?.takeUnless { !it.confirmed && it.expiresAt <= now }
            }
            when {
                live.values.any { it != null && it.dealId != id } -> ReservationResult.CONFLICT
                live.values.all { it != null } -> ReservationResult.ALREADY_RESERVED
                else -> {
                    live.forEach { (key, existing) -> if (existing == null) update("txid", key, id, expiresAt, false) }
                    ReservationResult.ACCEPTED
                }
            }
        }
    }

    private fun reserve(kind: String, key: String, dealId: ByteArray, expiresAt: Long, now: Long): ReservationResult {
        if (expiresAt <= now) return ReservationResult.EXPIRED
        return transaction {
            lock(kind, key)
            val existing = read(kind, key)
            when {
                existing == null || (!existing.confirmed && existing.expiresAt <= now) -> {
                    update(kind, key, dealId.toHex(), expiresAt, false)
                    ReservationResult.ACCEPTED
                }
                existing.dealId == dealId.toHex() -> ReservationResult.ALREADY_RESERVED
                else -> ReservationResult.CONFLICT
            }
        }
    }

    private data class Row(val dealId: String, val expiresAt: Long, val confirmed: Boolean)

    private fun lock(kind: String, key: String) {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?), hashtext(?))").use {
            it.setString(1, kind)
            it.setString(2, key)
            it.executeQuery().use { rs -> check(rs.next()) }
        }
    }

    private fun read(kind: String, key: String): Row? {
        connection.prepareStatement("SELECT deal_id, expires_at, confirmed FROM rosen_reservations WHERE kind=? AND object_key=? FOR UPDATE").use {
            it.setString(1, kind)
            it.setString(2, key)
            it.executeQuery().use { rs ->
                if (!rs.next()) return null
                return Row(rs.getString(1), rs.getLong(2), rs.getBoolean(3))
            }
        }
    }

    private fun update(kind: String, key: String, dealId: String, expiresAt: Long, confirmed: Boolean) {
        connection.prepareStatement(
            """
            INSERT INTO rosen_reservations(kind, object_key, deal_id, expires_at, confirmed) VALUES(?,?,?,?,?)
            ON CONFLICT(kind, object_key) DO UPDATE SET deal_id=EXCLUDED.deal_id, expires_at=EXCLUDED.expires_at, confirmed=EXCLUDED.confirmed
            """.trimIndent(),
        ).use {
            it.setString(1, kind)
            it.setString(2, key)
            it.setString(3, dealId)
            it.setLong(4, expiresAt)
            it.setBoolean(5, confirmed)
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

    override fun close() = connection.close()
}
