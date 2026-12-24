package p2pgate.rosen.connector.firo

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import p2pgate.rosen.evidence.AttestOutcome
import p2pgate.rosen.evidence.ChainBlockRef
import p2pgate.rosen.evidence.ChainRecipient
import p2pgate.rosen.evidence.EvidenceWatchStatus
import p2pgate.rosen.evidence.EventLocator
import p2pgate.rosen.evidence.PostgresEvidenceWatchStore
import p2pgate.rosen.evidence.testing.AcceptingSigner
import p2pgate.rosen.evidence.testing.conformanceIndexer
import p2pgate.rosen.evidence.testing.conformanceTerms
import p2pgate.rosen.evidence.testing.evidenceRequest
import p2pgate.rosen.evidence.testing.watchRequest
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.toHex

class FiroPostgresRecoveryTest {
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
    fun `signed Firo evidence survives restart replay lookup and reorg`() = runTest {
        val address = "firo-transparent-address"
        val script = "76a914000000000000000000000000000000000000000088ac"
        val txid = "ab".repeat(32)
        val commitment = ChainRecipient.commitment("firo", 7, 1, ByteArray(32) { 1 }, 0, script.hexToBytes(), 100_000)
        val terms = conformanceTerms(7, commitment)
        val rpc = FakeFiroRpc(address to script, txid).apply { head = 101 }
        lateinit var stamp: PaymentStamp
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val connector = FiroEvidenceConnector(7, "mainnet", conformanceIndexer(terms), store, AcceptingSigner(), 1, rpc)
            connector.register(watchRequest(terms, address))
            stamp = (connector.attest(evidenceRequest(terms, EventLocator(txid, 1))) as AttestOutcome.Accepted).stamp
        }
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val restored = store.find("firo", terms.dealId.toHex(), 0)
            assertEquals(EvidenceWatchStatus.SIGNED, restored?.status)
            assertEquals(EventLocator(txid, 1), restored?.locator)
            assertEquals(100L, restored?.inclusionHeight)
            assertEquals("block-100", restored?.inclusionBlockHash)
            assertEquals(stamp.eventDigest, restored?.eventDigest)
            assertEquals(terms.dealId.toHex(), store.dealForLocator("firo", EventLocator(txid, 1)))
            val connector = FiroEvidenceConnector(7, "mainnet", conformanceIndexer(terms), store, AcceptingSigner(), 1, rpc)
            assertTrue(connector.isCurrent(stamp))
            rpc.blocks[100] = ChainBlockRef(100, "reorged")
            connector.checkReorgs()
            assertEquals(EvidenceWatchStatus.REORGED, store.find("firo", terms.dealId.toHex(), 0)?.status)
            assertTrue(!connector.isCurrent(stamp))
        }
    }
}
