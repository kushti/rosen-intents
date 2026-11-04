package p2pgate.contracts

import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Monero oracle as a second deployment of the vendored `oracle.es`
 * (phase-1-monero-oracle.md §2.3/§7.3): a fresh (key, NFT) pair per fixture —
 * every `OracleFixture()` draws a new random oracle key, and its NFT id
 * derives from that key.
 *
 * Covers the oracle.es matrix against the Monero pair: rotation preserving
 * the NFT, increased value, wrong key, missing signature, NFT loss.
 * (The vault release/cross-oracle tests left with the vault scripts on
 * 2026-10-25 — the vault is p2pgate's, and its own suite covers it.)
 */
class MoneroOracleSpec {

    @Test
    fun `1 rotation by the monero oracle key preserving the NFT passes`() {
        val fx = OracleFixture()
        assertTrue(
            fx.verifySpend(
                fx.oracleTree, fx.oracleBox,
                inputs = listOf(fx.oracleBox),
                outputs = listOf(fx.oracleOut()),
                height = fx.creationHeight,
                secrets = listOf(fx.oracleKey),
            ),
        )
    }

    @Test
    fun `2 rotation to a box with increased value passes`() {
        val fx = OracleFixture()
        assertTrue(
            fx.verifySpend(
                fx.oracleTree, fx.oracleBox,
                inputs = listOf(fx.oracleBox),
                outputs = listOf(fx.oracleOut(value = fx.boxValue + 100_000L)),
                height = fx.creationHeight,
                secrets = listOf(fx.oracleKey),
            ),
        )
    }

    @Test
    fun `3 spend by a key other than the monero oracle key fails`() {
        val fx = OracleFixture()
        assertFalse(
            fx.verifySpend(
                fx.oracleTree, fx.oracleBox,
                inputs = listOf(fx.oracleBox),
                outputs = listOf(fx.oracleOut()),
                height = fx.creationHeight,
                secrets = listOf(fx.otherKey),
            ),
        )
    }

    @Test
    fun `4 spend without the oracle signature fails`() {
        val fx = OracleFixture()
        assertFalse(
            fx.verifySpend(
                fx.oracleTree, fx.oracleBox,
                inputs = listOf(fx.oracleBox),
                outputs = listOf(fx.oracleOut()),
                height = fx.creationHeight,
            ),
        )
    }

    @Test
    fun `5 rotation output missing the NFT fails`() {
        val fx = OracleFixture()
        assertFalse(
            fx.verifySpend(
                fx.oracleTree, fx.oracleBox,
                inputs = listOf(fx.oracleBox),
                outputs = listOf(
                    SigmaBridge.candidate(
                        fx.boxValue, fx.oracleTree, fx.creationHeight,
                        SigmaBridge.emptyTokens(), SigmaBridge.emptyRegs(),
                    ),
                ),
                height = fx.creationHeight,
                secrets = listOf(fx.oracleKey),
            ),
        )
    }
}
