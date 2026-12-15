package p2pgate.rosen.evidence

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EvidenceWatchStoreTest {
    private lateinit var postgres: EmbeddedPostgres
    private lateinit var jdbcUrl: String

    @BeforeTest
    fun startDatabase() {
        postgres = EmbeddedPostgres.builder().start()
        jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
    }

    @AfterTest
    fun stopDatabase() {
        postgres.close()
    }

    @Test
    fun `composite watch and locator identities survive restart and Monero migration`() {
        val first = watch("monero", 0, 0)
        val second = watch("monero", 1, 1)
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            store.register(first)
            store.register(second)
            store.update(first.copy(status = EvidenceWatchStatus.SIGNED, eventDigest = "ab".repeat(32)))
            assertEquals(first.dealId, store.dealForLocator("monero", EventLocator("cd".repeat(32), 0)))
            assertEquals(second.dealId, store.dealForLocator("monero", EventLocator("cd".repeat(32), 1)))
            assertNotNull(store.findByDigest(first.dealId, 0, "ab".repeat(32)))
            assertFailsWith<Exception> {
                store.update(second.copy(locator = EventLocator("cd".repeat(32), 0)))
            }
        }
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            assertEquals(2, store.byStatus().size)
            assertEquals(EvidenceWatchStatus.SIGNED, store.find("monero", first.dealId, 0)?.status)
        }
    }

    @Test
    fun `existing Monero rows migrate with zero event index`() {
        java.sql.DriverManager.getConnection(jdbcUrl, "postgres", "postgres").use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE TABLE rosen_watches(deal_id TEXT PRIMARY KEY, encoded_terms TEXT NOT NULL, address TEXT NOT NULL, report_kind INTEGER NOT NULL, amount TEXT NOT NULL, expires_at BIGINT NOT NULL, min_confirmations INTEGER NOT NULL, status TEXT NOT NULL, txid TEXT, proof TEXT, inclusion_height BIGINT, inclusion_block_hash TEXT, event_digest TEXT, reject_reason TEXT)")
                it.executeUpdate("INSERT INTO rosen_watches VALUES('${"01".repeat(32)}','00','address',0,'100',1000,10,'SIGNED','${"cd".repeat(32)}','proof',100,'block','${"ab".repeat(32)}',NULL)")
            }
        }
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val migrated = store.find("monero", "01".repeat(32), 0)
            assertEquals(0L, migrated?.locator?.eventIndex)
            assertEquals("ab".repeat(32), migrated?.eventDigest)
        }
    }

    private fun watch(chain: String, kind: Int, index: Long) = EvidenceWatch(
        chainId = chain, dealId = "01".repeat(32), encodedTerms = byteArrayOf(0), address = "address",
        recipientCommitment = ByteArray(32) { 1 }, assetId = ByteArray(32), reportKind = kind,
        amount = 100_000uL, expiresAt = 1000, minConfirmations = 1,
        locator = EventLocator("cd".repeat(32), index), inclusionHeight = 100, inclusionBlockHash = "block",
    )
}
