package p2pgate.rosen.connector.parano1d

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

class Parano1dPostgresRecoveryTest {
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
    fun `maximum receipt and signed evidence survive restart replay lookup and reorg`() = runTest {
        val address = "o1recipient"
        val owner = "11".repeat(32)
        val txid = "ab".repeat(32)
        val proof = "ab".repeat(128 * 1024)
        val commitment = ChainRecipient.commitment("parano1d", 8, 1, ByteArray(32) { 1 }, 0, owner.hexToBytes(), 100_000)
        val terms = conformanceTerms(8, commitment)
        val rpc = FakeParano1dRpc(address, owner, txid).apply { head = 117 }
        lateinit var stamp: PaymentStamp
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val connector = Parano1dEvidenceConnector(8, "mainnet", conformanceIndexer(terms), store, AcceptingSigner(), 18, rpc)
            connector.register(watchRequest(terms, address))
            stamp = (connector.attest(evidenceRequest(terms, EventLocator(txid)).copy(proof = proof)) as AttestOutcome.Accepted).stamp
        }
        PostgresEvidenceWatchStore(jdbcUrl).use { store ->
            val restored = store.find("parano1d", terms.dealId.toHex(), 0)
            assertEquals(EvidenceWatchStatus.SIGNED, restored?.status)
            assertEquals(proof.length, restored?.proof?.length)
            assertTrue(restored?.proof == proof)
            assertEquals(EventLocator(txid), restored?.locator)
            assertEquals(100L, restored?.inclusionHeight)
            assertEquals("block-100", restored?.inclusionBlockHash)
            assertEquals(stamp.eventDigest, restored?.eventDigest)
            assertEquals(terms.dealId.toHex(), store.dealForLocator("parano1d", EventLocator(txid)))
            val connector = Parano1dEvidenceConnector(8, "mainnet", conformanceIndexer(terms), store, AcceptingSigner(), 18, rpc)
            assertTrue(connector.isCurrent(stamp))
            rpc.blocks[100] = ChainBlockRef(100, "reorged")
            connector.checkReorgs()
            assertEquals(EvidenceWatchStatus.REORGED, store.find("parano1d", terms.dealId.toHex(), 0)?.status)
            assertTrue(!connector.isCurrent(stamp))
        }
    }
}
