package p2pgate.monero.verifier

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `ERGO_CHAIN_SOURCE` (`phase-1-monero-oracle.md` §4.1): explorer is the
 * default and requires `ERGO_EXPLORER_URL`; `node` uses the node for box
 * lookup and must not require an explorer at all.
 */
class ConfigSpec {

    private fun baseEnv(): Map<String, String> = mapOf(
        "MONERO_NETWORK" to "mainnet",
        "MONERO_DAEMON_URL" to "http://daemon.invalid/",
        "MONERO_WALLET_RPC_URL" to "http://wallet.invalid/",
        "ERGO_NODE_URL" to "http://node.invalid/",
        "ERGO_EXPLORER_URL" to "http://explorer.invalid/",
        "ORACLE_KEYSTORE_FILE" to "/tmp/oracle.keystore",
        "ORACLE_KEYSTORE_PASS" to "unused",
        "ORACLE_BOX_ID" to "aa".repeat(32),
        "ORACLE_ERGO_TREE_HEX" to "00",
        "ORACLE_NFT_ID" to "bb".repeat(32),
        "WATCH_TOKEN" to "test-watch-token",
    )

    @Test
    fun `explorer is the default chain source`() {
        val config = Config.fromEnv(baseEnv())
        assertEquals(ErgoChainSource.EXPLORER, config.ergoChainSource)
        assertEquals("http://explorer.invalid", config.ergoExplorerUrl)
        assertEquals("http://node.invalid", config.ergoNodeUrl)
    }

    @Test
    fun `node source does not require an explorer URL`() {
        val env = baseEnv().minus("ERGO_EXPLORER_URL") + ("ERGO_CHAIN_SOURCE" to "node")
        val config = Config.fromEnv(env)
        assertEquals(ErgoChainSource.NODE, config.ergoChainSource)
        assertEquals("http://node.invalid", config.ergoExplorerUrl)
    }

    @Test
    fun `explorer source fails fast without ERGO_EXPLORER_URL`() {
        val env = baseEnv().minus("ERGO_EXPLORER_URL")
        val failure = assertFailsWith<IllegalArgumentException> { Config.fromEnv(env) }
        assertTrue(failure.message!!.contains("ERGO_EXPLORER_URL"))
        assertTrue(failure.message!!.contains("ERGO_CHAIN_SOURCE=node"))
    }

    @Test
    fun `unknown chain source is rejected`() {
        val env = baseEnv() + ("ERGO_CHAIN_SOURCE" to "daemon")
        val failure = assertFailsWith<IllegalArgumentException> { Config.fromEnv(env) }
        assertTrue(failure.message!!.contains("ERGO_CHAIN_SOURCE"))
    }
}
