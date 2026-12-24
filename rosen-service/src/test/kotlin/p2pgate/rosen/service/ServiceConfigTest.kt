package p2pgate.rosen.service

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ServiceConfigTest {
    @Test
    fun `Parano1d source quotes require core and fresh-address wallet endpoints`() {
        val config = ServiceConfig.fromEnv(requiredEnv())
        assertEquals(8, config.evidence.wireChainId("parano1d"))
        assertEquals(18, config.evidence.confirmations("parano1d"))
        assertEquals("http://parano1d-wallet:9601", config.evidence.parano1dWalletRpcUrl)
        assertFailsWith<IllegalArgumentException> {
            ServiceConfig.fromEnv(requiredEnv() - "PARANO1D_WALLET_RPC_URL")
        }
        assertFailsWith<IllegalArgumentException> {
            ServiceConfig.fromEnv(requiredEnv() - "PARANO1D_RPC_URL")
        }
    }

    @Test
    fun `Firo endpoint and paired credentials are validated`() {
        val config = ServiceConfig.fromEnv(requiredEnv(sourceChain = 7) + mapOf(
            "FIRO_RPC_URL" to "http://firo:8888",
            "FIRO_RPC_USERNAME" to "firo",
            "FIRO_RPC_PASSWORD" to "secret",
        ))
        assertEquals(7, config.evidence.wireChainId("firo"))
        assertFailsWith<IllegalArgumentException> {
            ServiceEvidenceSettings(
                connectors = setOf("firo"), networks = emptyMap(), confirmations = emptyMap(),
                firoRpcUrl = "http://firo", firoRpcUsername = "user",
            )
        }
    }

    private fun requiredEnv(sourceChain: Int = 8): Map<String, String> {
        val native = "00".repeat(32)
        val collateral = "bb".repeat(32)
        return mapOf(
            "ROSEN_DESCRIPTOR" to "build/test-descriptor.json",
            "ROSEN_VAULT_ID" to "01".repeat(32),
            "ROSEN_SOURCE_POOL_ID" to "02".repeat(32),
            "ROSEN_DESTINATION_POOL_ID" to "03".repeat(32),
            "CHAIN_START_HEIGHT" to "1",
            "ERGO_NODE_URL" to "http://ergo:9053",
            "POSTGRES_JDBC_URL" to "jdbc:postgresql://localhost/rosen",
            "POSTGRES_USER" to "rosen",
            "POSTGRES_PASSWORD" to "password",
            "ROSEN_OWNER_KEYSTORE_FILE" to "build/owner.key",
            "ROSEN_OWNER_KEYSTORE_PASS" to "secret",
            "NOSTR_KEYSTORE_FILE" to "build/nostr.key",
            "NOSTR_KEYSTORE_PASS" to "secret",
            "NOSTR_RELAYS" to "wss://relay-one,wss://relay-two",
            "SERVICE_READ_TOKEN" to "r".repeat(32),
            "SERVICE_WRITE_TOKEN" to "w".repeat(32),
            "SERVICE_QUOTE_PAIRS" to "$sourceChain:$native:4:$collateral:1:1:10000:1:1000000",
            "PARANO1D_RPC_URL" to "http://parano1d:9601",
            "PARANO1D_WALLET_RPC_URL" to "http://parano1d-wallet:9601",
        )
    }
}
