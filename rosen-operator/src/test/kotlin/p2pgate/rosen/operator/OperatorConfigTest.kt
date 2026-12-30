package p2pgate.rosen.operator

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class OperatorConfigTest {
    @Test
    fun `configuration validates roles secrets and safe control defaults`() {
        val config = config()
        assertEquals(setOf(OperatorRole.ATTESTATION, OperatorRole.SOURCE), config.roles)
        assertEquals("127.0.0.1", config.httpHost)
        assertTrue(!config.mcpControlEnabled)
        assertTrue(!config.toString().contains("secret"))
        assertTrue(!config.toString().contains("password"))
    }

    @Test
    fun `payment roles require Monero endpoints and control requires a scoped token`() {
        assertFailsWith<IllegalArgumentException> { config(moneroDaemonUrl = null) }
        assertFailsWith<IllegalArgumentException> { config(moneroWalletRpcUrl = null) }
        assertFailsWith<IllegalArgumentException> { config(control = true, controlToken = null) }
        assertFailsWith<IllegalArgumentException> { config(readOnly = true, control = true, controlToken = "c".repeat(32)) }
        assertFailsWith<IllegalArgumentException> { config(readToken = "short") }
    }

    @Test
    fun `connector settings validate endpoints and expose chain policies`() {
        assertFailsWith<IllegalArgumentException> { EvidenceSettings(connectors = setOf("bitcoin")) }
        assertFailsWith<IllegalArgumentException> { EvidenceSettings(connectors = setOf("firo")) }
        assertFailsWith<IllegalArgumentException> { EvidenceSettings(connectors = setOf("parano1d")) }
        val settings = EvidenceSettings(
            connectors = setOf("monero", "bitcoin", "ergo", "tron", "ethereum", "firo", "parano1d"),
            moneroDaemonUrl = "http://monero:18081",
            moneroWalletRpcUrl = "http://monero:18083",
            bitcoinRpcUrl = "http://bitcoin:8332",
            tronRpcUrl = "http://tron:8090",
            ethereumRpcUrl = "http://ethereum:8545",
            firoRpcUrl = "http://firo:8888",
            parano1dRpcUrl = "http://parano1d:9601",
        )
        assertEquals(3, settings.wireChainId("bitcoin"))
        assertEquals("mainnet", settings.network("tron"))
        assertEquals(10, settings.confirmations("ethereum"))
        assertEquals(7, settings.wireChainId("firo"))
        assertEquals(8, settings.wireChainId("parano1d"))
        assertEquals(18, settings.confirmations("parano1d"))
    }

    @Test
    fun `environment configures all connectors and attestation only needs no evidence endpoints`() {
        val attestation = OperatorConfig.fromEnv(requiredEnv() + mapOf("ROSEN_ROLES" to "attestation"))
        assertEquals(setOf("monero", "bitcoin", "ergo", "tron", "ethereum", "firo", "parano1d"), attestation.evidence.connectors)
        assertEquals(4, attestation.evidence.wireChainId("ergo"))
        assertEquals(null, attestation.evidence.ergoAssetId)
        val payment = OperatorConfig.fromEnv(requiredEnv() + mapOf(
            "ROSEN_ROLES" to "source",
            "MONERO_DAEMON_URL" to "http://monero:18081",
            "MONERO_WALLET_RPC_URL" to "http://monero:18083",
            "BITCOIN_RPC_URL" to "http://bitcoin:8332",
            "TRON_RPC_URL" to "http://tron:8090",
            "ETHEREUM_RPC_URL" to "http://ethereum:8545",
            "FIRO_RPC_URL" to "http://firo:8888",
            "FIRO_RPC_USERNAME" to "firo",
            "FIRO_RPC_PASSWORD" to "secret",
            "PARANO1D_RPC_URL" to "http://parano1d:9601",
            "PARANO1D_RPC_TOKEN" to "token",
            "TRON_TOKEN_CONTRACTS" to "${"09".repeat(32)}:TR7NHqjeKQxGTCi8q8ZY4pL8otSzgjLj6t",
            "ETHEREUM_TOKEN_CONTRACTS" to "${"09".repeat(32)}:${"22".repeat(20)}",
            "ERGO_ASSET_ID" to "09".repeat(32),
        ))
        assertEquals(5, payment.evidence.wireChainId("tron"))
        assertEquals(1, payment.evidence.tronTokenContracts.size)
        assertEquals(1, payment.evidence.ethereumTokenContracts.size)
        assertEquals("09".repeat(32), payment.evidence.ergoAssetId)
        assertFailsWith<IllegalArgumentException> { EvidenceSettings(ergoAssetId = "bad") }
        assertFailsWith<IllegalArgumentException> {
            EvidenceSettings(connectors = setOf("firo"), firoRpcUrl = "http://firo", firoRpcUsername = "user")
        }
    }

    internal fun requiredEnv() = mapOf(
        "ROSEN_DESCRIPTOR" to "build/test-descriptor.json",
        "CHAIN_START_HEIGHT" to "1",
        "ERGO_NODE_URL" to "http://ergo:9053",
        "POSTGRES_JDBC_URL" to "jdbc:postgresql://localhost/rosen",
        "POSTGRES_USER" to "rosen",
        "POSTGRES_PASSWORD" to "password",
        "ROSEN_POOL_ID" to "01".repeat(32),
        "ROSEN_OPERATOR_INDEX" to "0",
        "ROSEN_OPERATOR_KEYSTORE_FILE" to "build/operator.key",
        "ROSEN_OPERATOR_KEYSTORE_PASS" to "secret",
        "NOSTR_KEYSTORE_FILE" to "build/nostr.key",
        "NOSTR_KEYSTORE_PASS" to "secret",
        "NOSTR_RELAYS" to "ws://localhost:7000",
        "MCP_READ_TOKEN" to "r".repeat(32),
        "EVIDENCE_CONNECTORS" to "monero,bitcoin,ergo,tron,ethereum,firo,parano1d",
    )

    private fun config(
        moneroDaemonUrl: String? = "http://monero:18081",
        moneroWalletRpcUrl: String? = "http://monero:18083",
        control: Boolean = false,
        controlToken: String? = null,
        readOnly: Boolean = false,
        readToken: String = "r".repeat(32),
    ) = OperatorConfig(
        descriptorFile = File("build/test-descriptor.json"),
        ergoNodeUrl = "http://ergo:9053",
        ergoNodeApiKey = null,
        jdbcUrl = "jdbc:postgresql://localhost/rosen",
        jdbcUser = "rosen",
        jdbcPassword = "password",
        poolId = "01".repeat(32),
        operatorIndex = 0,
        roles = setOf(OperatorRole.ATTESTATION, OperatorRole.SOURCE),
        operatorKeystoreFile = File("build/operator.key"),
        operatorKeystorePass = "secret",
        nostrKeystoreFile = File("build/nostr.key"),
        nostrKeystorePass = "secret",
        relayUrls = listOf("ws://localhost:7000"),
        evidence = EvidenceSettings(moneroDaemonUrl = moneroDaemonUrl, moneroWalletRpcUrl = moneroWalletRpcUrl),
        httpHost = "127.0.0.1",
        httpPort = 9090,
        mcpReadToken = readToken,
        mcpControlEnabled = control,
        mcpControlToken = controlToken,
        readOnly = readOnly,
        approvalExpirySeconds = 300,
        syncPollMs = 2_000,
        evidencePollMs = 5_000,
        snapshotIntervalBlocks = 100,
        chainStartHeight = 1,
    )
}
