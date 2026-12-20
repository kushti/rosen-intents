package p2pgate.monero

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** CLI proof-message behavior from `specs/monero-implementation.md` §3.1. */
class CliTest {

    private val dealId = ByteArray(32) { (it * 7 + 3).toByte() }

    @Test
    fun `proof-message equals the direct proofMessage call`() {
        val actual = Cli.run(arrayOf("proof-message", "--deal-id", dealId.toHex()))
        assertEquals(ProofMessage.proofMessage(dealId), actual)
        assertEquals(94, actual.length)
    }

    @Test
    fun `a 31-byte deal id is rejected`() {
        assertFailsWith<IllegalArgumentException> {
            Cli.run(arrayOf("proof-message", "--deal-id", "ab".repeat(31)))
        }
    }
}
