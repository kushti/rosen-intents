package p2pgate.monero

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * `phase-1-deployment.md` §3 step 8: the CLI prints the exact 90-byte
 * p2pgate proof message the seller signs with `get_tx_proof`, byte-for-byte
 * what [ProofMessage.dealProofMessage] produces.
 */
class CliTest {

    private val dealId = ByteArray(32) { (it * 7 + 3).toByte() }

    @Test
    fun `proof-message equals the direct dealProofMessage call`() {
        assertEquals(
            ProofMessage.dealProofMessage(dealId),
            Cli.run(arrayOf("proof-message", "--deal-id", dealId.toHex())),
        )
    }

    @Test
    fun `a 31-byte deal id is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            Cli.run(arrayOf("proof-message", "--deal-id", "ab".repeat(31)))
        }
    }
}
