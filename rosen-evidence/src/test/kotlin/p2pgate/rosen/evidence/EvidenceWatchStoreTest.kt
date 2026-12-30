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

    @Test
    fun `binding a payment set is atomic in memory and in Postgres`() {
        bindingRules(InMemoryEvidenceWatchStore())
        PostgresEvidenceWatchStore(jdbcUrl).use { bindingRules(it) }
        // Claims and the set survive a restart.
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val restored = store.find("monero", "0a".repeat(32), 0)
            assertEquals(listOf("11".repeat(32), "22".repeat(32)), restored?.payments?.map { it.locator.transactionId })
            assertEquals(listOf("k1", "k2"), restored?.payments?.first()?.outputKeys)
            assertEquals(true, restored?.payments?.first()?.reservesOutputs)
            assertEquals("0a".repeat(32), store.dealForLocator("monero", EventLocator("22".repeat(32))))
        }
    }

    private fun bindingRules(store: EvidenceWatchStore) {
        fun open(deal: String) = EvidenceWatch(
            chainId = "monero", dealId = deal, encodedTerms = byteArrayOf(0), address = "address",
            recipientCommitment = ByteArray(0), assetId = ByteArray(0), reportKind = 0,
            amount = 100_000uL, expiresAt = 1000, minConfirmations = 1,
        )
        fun payment(txid: String, vararg keys: String) = EvidencePayment(EventLocator(txid), "proof", 100, "block", keys.toList(), reservesOutputs = true)
        fun bound(deal: String, digest: String, vararg payments: EvidencePayment) = open(deal).copy(
            status = EvidenceWatchStatus.CONFIRMING, locator = payments.first().locator, proof = payments.first().proof,
            inclusionHeight = payments.first().inclusionHeight, inclusionBlockHash = payments.first().inclusionBlockHash,
            eventDigest = digest, payments = payments.toList(),
        )
        val a = "0a".repeat(32)
        val b = "0b".repeat(32)
        val c = "0c".repeat(32)
        listOf(a, b, c).forEach { store.register(open(it)) }
        val first = bound(a, "d1".repeat(32), payment("11".repeat(32), "k1", "k2"), payment("22".repeat(32), "k3"))

        assertEquals(EvidenceBindResult.Bound, store.bind(first))
        assertEquals(a, store.dealForLocator("monero", EventLocator("22".repeat(32))))
        assertEquals(2, store.find("monero", a, 0)?.payments?.size)
        // The same binding again, as after a restart, and its move to SIGNED.
        assertEquals(EvidenceBindResult.Bound, store.bind(first.copy(status = EvidenceWatchStatus.SIGNED)))
        // Another digest for the same watch.
        assertEquals(EvidenceBindResult.AlreadyBound, store.bind(bound(a, "d2".repeat(32), payment("33".repeat(32), "k4"), payment("44".repeat(32), "k5"))))
        // A second deal cannot take the set's second payment, or an output key the set already counted.
        assertEquals(EvidenceBindResult.LocatorTaken, store.bind(bound(b, "d3".repeat(32), payment("22".repeat(32), "k6"), payment("55".repeat(32), "k7"))))
        assertEquals(EvidenceBindResult.OutputKeyTaken, store.bind(bound(b, "d3".repeat(32), payment("55".repeat(32), "k3"), payment("66".repeat(32), "k7"))))
        assertEquals(EvidenceWatchStatus.WATCHING, store.find("monero", b, 0)?.status)
        assertEquals(null, store.dealForLocator("monero", EventLocator("55".repeat(32))))

        // A binding that was never signed can be released; a signed one cannot.
        val unsigned = bound(b, "d3".repeat(32), payment("55".repeat(32), "k8"), payment("66".repeat(32), "k9"))
        assertEquals(EvidenceBindResult.Bound, store.bind(unsigned))
        store.unbind(unsigned)
        assertEquals(null, store.find("monero", b, 0)?.eventDigest)
        assertEquals(null, store.dealForLocator("monero", EventLocator("66".repeat(32))))
        assertEquals(EvidenceBindResult.Bound, store.bind(bound(c, "d4".repeat(32), payment("66".repeat(32), "k9"), payment("77".repeat(32), "k8"))))
        store.unbind(first)
        assertEquals(EvidenceWatchStatus.SIGNED, store.find("monero", a, 0)?.status)
        assertEquals(a, store.dealForLocator("monero", EventLocator("11".repeat(32))))

        // A late request with the digest of a SIGNED binding changes nothing: no downgrade, no rewrite.
        val late = first.copy(payments = first.payments.map { it.copy(inclusionBlockHash = "other") })
        assertEquals(EvidenceBindResult.Bound, store.bind(late))
        store.unbind(late)
        assertEquals(EvidenceWatchStatus.SIGNED, store.find("monero", a, 0)?.status)
        assertEquals("block", store.find("monero", a, 0)?.payments?.last()?.inclusionBlockHash)

        // A status change applies only while the stored watch still holds the digest it was decided on,
        // and REORGED is final: it is not released and not changed again.
        val held = store.find("monero", c, 0)!!
        assertEquals(false, store.transition(open(c), EvidenceWatchStatus.EXPIRED))
        assertEquals(EvidenceWatchStatus.CONFIRMING, store.find("monero", c, 0)?.status)
        assertEquals(true, store.transition(held, EvidenceWatchStatus.REORGED))
        store.unbind(held)
        assertEquals(false, store.transition(held, EvidenceWatchStatus.EXPIRED))
        assertEquals(EvidenceWatchStatus.REORGED, store.find("monero", c, 0)?.status)
        assertEquals(held.eventDigest, store.find("monero", c, 0)?.eventDigest)
        assertEquals(c, store.dealForLocator("monero", EventLocator("77".repeat(32))))

        // A reorged watch takes no new binding.
        store.update(store.find("monero", a, 0)!!.copy(status = EvidenceWatchStatus.REORGED))
        assertEquals(EvidenceBindResult.AlreadyBound, store.bind(first))
    }

    @Test
    fun `reservations belong to a deal and a report kind in memory and in Postgres`() {
        reservationRules(InMemoryEvidenceWatchStore())
        PostgresEvidenceWatchStore(jdbcUrl).use { reservationRules(it) }
        // A payment that reserves nothing is stored as such.
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            assertEquals(false, store.find("monero", "0f".repeat(32), 0)?.payments?.single()?.reservesOutputs)
        }
    }

    private fun reservationRules(store: EvidenceWatchStore) {
        fun open(deal: String, kind: Int) = EvidenceWatch(
            chainId = "monero", dealId = deal, encodedTerms = byteArrayOf(0), address = "address",
            recipientCommitment = ByteArray(0), assetId = ByteArray(0), reportKind = kind,
            amount = 100_000uL, expiresAt = 1000, minConfirmations = 1,
        )
        fun payment(txid: String, key: String, reserves: Boolean = true) = EvidencePayment(EventLocator(txid), "proof", 100, "block", listOf(key), reserves)
        fun bound(deal: String, kind: Int, digest: String, payment: EvidencePayment) = open(deal, kind).copy(
            status = EvidenceWatchStatus.CONFIRMING, locator = payment.locator, proof = payment.proof,
            inclusionHeight = payment.inclusionHeight, inclusionBlockHash = payment.inclusionBlockHash,
            eventDigest = digest, payments = listOf(payment),
        )
        val d = "0d".repeat(32)
        val e = "0e".repeat(32)
        val f = "0f".repeat(32)
        val g = "1a".repeat(32)
        val t1 = "11".repeat(32)
        val t2 = "22".repeat(32)
        listOf(d to 0, d to 1, e to 0, f to 0, g to 0).forEach { (deal, kind) -> store.register(open(deal, kind)) }

        // The two report kinds of one deal are two watches: one cannot take the other's payment or output.
        val source = bound(d, 0, "e1".repeat(32), payment(t1, "k1"))
        assertEquals(EvidenceBindResult.Bound, store.bind(source))
        assertEquals(EvidenceBindResult.LocatorTaken, store.bind(bound(d, 1, "e2".repeat(32), payment(t1, "k9"))))
        assertEquals(EvidenceBindResult.OutputKeyTaken, store.bind(bound(d, 1, "e2".repeat(32), payment(t2, "k1"))))
        assertEquals(EvidenceWatchStatus.WATCHING, store.find("monero", d, 1)?.status)

        // Releasing one of them leaves what the other holds.
        val destination = bound(d, 1, "e2".repeat(32), payment(t2, "k2"))
        assertEquals(EvidenceBindResult.Bound, store.bind(destination))
        assertEquals(EvidenceBindResult.Bound, store.bind(source.copy(status = EvidenceWatchStatus.SIGNED)))
        store.unbind(destination)
        assertEquals(null, store.find("monero", d, 1)?.eventDigest)
        assertEquals(EvidenceBindResult.LocatorTaken, store.bind(bound(e, 0, "e3".repeat(32), payment(t1, "k7"))))
        assertEquals(EvidenceBindResult.OutputKeyTaken, store.bind(bound(e, 0, "e3".repeat(32), payment("33".repeat(32), "k1"))))
        assertEquals(EvidenceBindResult.Bound, store.bind(bound(e, 0, "e3".repeat(32), payment(t2, "k2"))))

        // A payment that does not reserve its outputs is still checked against the reserved ones,
        // and leaves its own free for a later watch.
        assertEquals(EvidenceBindResult.OutputKeyTaken, store.bind(bound(f, 0, "e4".repeat(32), payment("44".repeat(32), "k1", reserves = false))))
        assertEquals(EvidenceBindResult.Bound, store.bind(bound(f, 0, "e4".repeat(32), payment("44".repeat(32), "k5", reserves = false))))
        assertEquals(EvidenceBindResult.Bound, store.bind(bound(g, 0, "e5".repeat(32), payment("55".repeat(32), "k5"))))

        // A signed watch can be reorged and cannot expire.
        val signed = store.find("monero", d, 0)!!
        assertEquals(EvidenceWatchStatus.SIGNED, signed.status)
        assertEquals(false, store.transition(signed, EvidenceWatchStatus.EXPIRED))
        assertEquals(EvidenceWatchStatus.SIGNED, store.find("monero", d, 0)?.status)
        assertEquals(true, store.transition(store.find("monero", g, 0)!!, EvidenceWatchStatus.EXPIRED))
        assertEquals(true, store.transition(signed, EvidenceWatchStatus.REORGED))
    }

    private fun watch(chain: String, kind: Int, index: Long) = EvidenceWatch(
        chainId = chain, dealId = "01".repeat(32), encodedTerms = byteArrayOf(0), address = "address",
        recipientCommitment = ByteArray(32) { 1 }, assetId = ByteArray(32), reportKind = kind,
        amount = 100_000uL, expiresAt = 1000, minConfirmations = 1,
        locator = EventLocator("cd".repeat(32), index), inclusionHeight = 100, inclusionBlockHash = "block",
    )
}
