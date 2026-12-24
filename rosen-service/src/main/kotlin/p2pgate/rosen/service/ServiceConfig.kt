package p2pgate.rosen.service

import java.io.File
import p2pgate.rosen.offchain.RosenCanaryDescriptor
import p2pgate.rosen.offchain.hexToBytes
import kotlinx.serialization.json.Json

data class ServiceEvidenceSettings(
    val connectors: Set<String>,
    val wireChainIds: Map<String, Int> = mapOf("monero" to 1, "bitcoin" to 3, "ergo" to 4, "tron" to 5, "ethereum" to 6, "firo" to 7, "parano1d" to 8),
    val networks: Map<String, String>,
    val confirmations: Map<String, Int>,
    val moneroDaemonUrl: String? = null,
    val moneroWalletRpcUrl: String? = null,
    val bitcoinRpcUrl: String? = null,
    val tronRpcUrl: String? = null,
    val ethereumRpcUrl: String? = null,
    val firoRpcUrl: String? = null,
    val firoRpcUsername: String? = null,
    val firoRpcPassword: String? = null,
    val parano1dRpcUrl: String? = null,
    val parano1dRpcToken: String? = null,
    val parano1dWalletRpcUrl: String? = null,
    val parano1dWalletRpcToken: String? = null,
    val tronTokenContracts: Map<String, String> = emptyMap(),
    val ethereumTokenContracts: Map<String, String> = emptyMap(),
    val ergoAssetId: String? = null,
) {
    init {
        require((firoRpcUsername == null) == (firoRpcPassword == null)) {
            "FIRO_RPC_USERNAME and FIRO_RPC_PASSWORD must be configured together"
        }
        if ("firo" in connectors) require(!firoRpcUrl.isNullOrBlank()) { "FIRO_RPC_URL is required for Firo connector" }
        if ("parano1d" in connectors) require(!parano1dRpcUrl.isNullOrBlank()) { "PARANO1D_RPC_URL is required for Parano1d connector" }
    }

    fun wireChainId(chain: String) = wireChainIds.getValue(chain)
    fun network(chain: String) = networks[chain] ?: "mainnet"
    fun confirmations(chain: String) = confirmations[chain] ?: serviceDefaultConfirmations(chain)
}

private fun serviceDefaultConfirmations(chain: String): Int = if (chain == "parano1d") 18 else 10

class ServiceConfig(
    val descriptorFile: File,
    val ergoNodeUrl: String,
    val ergoNodeApiKey: String?,
    val jdbcUrl: String,
    val jdbcUser: String,
    val jdbcPassword: String,
    val vaultIds: List<String>,
    val sourcePoolId: String,
    val destinationPoolId: String,
    val ownerKeystoreFile: File,
    val ownerKeystorePass: String,
    val nostrKeystoreFile: File,
    val nostrKeystorePass: String,
    val relayUrls: List<String>,
    val httpHost: String,
    val httpPort: Int,
    val readToken: String,
    val writeToken: String,
    val quotePairs: List<QuotePairPolicy>,
    val configuredDeposits: Map<Int, String>,
    val evidence: ServiceEvidenceSettings,
    val chainStartHeight: Int,
    val snapshotIntervalBlocks: Int,
    val syncPollMs: Long,
    val workPollMs: Long,
) {
    init {
        require(ergoNodeUrl.isNotBlank() && jdbcUrl.startsWith("jdbc:postgresql:"))
        require(vaultIds.isNotEmpty() && vaultIds.distinct().size == vaultIds.size && vaultIds.all { it.length == 64 }) { "ROSEN_VAULT_IDS must contain unique 32-byte vault ids" }
        require(sourcePoolId.length == 64 && destinationPoolId.length == 64)
        require(relayUrls.isNotEmpty() && relayUrls.all { it.startsWith("ws://") || it.startsWith("wss://") })
        require(httpPort in 1..65535)
        require(readToken.length >= 32 && writeToken.length >= 32 && readToken != writeToken)
        require(quotePairs.isNotEmpty() && chainStartHeight >= 0 && snapshotIntervalBlocks > 0)
        require(syncPollMs >= 100 && workPollMs >= 100)
        val requiredChains = quotePairs.flatMap { listOf(it.sourceChain, it.destinationChain) }.toSet()
        requiredChains.forEach { chain ->
            val key = evidence.wireChainIds.entries.firstOrNull { it.value == chain }?.key ?: error("unsupported wire chain $chain")
            require(key in evidence.connectors) { "evidence connector $key is required by quote policy" }
        }
        evidence.wireChainIds["parano1d"]?.let { chainId ->
            if (quotePairs.any { it.sourceChain == chainId }) {
                require(!evidence.parano1dWalletRpcUrl.isNullOrBlank()) { "PARANO1D_WALLET_RPC_URL is required for Parano1d source quotes" }
            }
        }
    }

    fun deployment() = Json.decodeFromString(RosenCanaryDescriptor.serializer(), descriptorFile.readText()).also {
        it.validate()
        require(it.vault.vaultNftId in vaultIds) { "descriptor genesis vault must be included in configured vaults" }
        require(it.pools.any { pool -> pool.poolNftId == sourcePoolId } && it.pools.any { pool -> pool.poolNftId == destinationPoolId }) {
            "configured pools are absent from descriptor"
        }
    }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): ServiceConfig {
            fun required(name: String) = env[name]?.takeIf { it.isNotBlank() } ?: error("required environment variable $name is not set")
            val pairs = quotePairs(required("SERVICE_QUOTE_PAIRS"))
            val defaultIds = mapOf("monero" to 1, "bitcoin" to 3, "ergo" to 4, "tron" to 5, "ethereum" to 6, "firo" to 7, "parano1d" to 8)
            val ids = defaultIds.mapValues { (chain, default) -> env["${chain.uppercase()}_WIRE_CHAIN_ID"]?.toIntOrNull() ?: default }
            val defaultConnectors = pairs.flatMap { pair -> listOf(pair.sourceChain, pair.destinationChain) }
                .map { chain -> ids.entries.firstOrNull { it.value == chain }?.key ?: error("unsupported wire chain $chain") }.toSet()
            val connectors = (env["EVIDENCE_CONNECTORS"] ?: defaultConnectors.joinToString(","))
                .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            val evidence = ServiceEvidenceSettings(
                connectors = connectors,
                wireChainIds = ids,
                networks = connectors.associateWith { env["${it.uppercase()}_NETWORK"] ?: "mainnet" },
                confirmations = connectors.associateWith { env["${it.uppercase()}_CONFIRMATIONS"]?.toIntOrNull() ?: serviceDefaultConfirmations(it) },
                moneroDaemonUrl = env["MONERO_DAEMON_URL"]?.trimEnd('/'),
                moneroWalletRpcUrl = env["MONERO_WALLET_RPC_URL"]?.trimEnd('/'),
                bitcoinRpcUrl = env["BITCOIN_RPC_URL"],
                tronRpcUrl = env["TRON_RPC_URL"],
                ethereumRpcUrl = env["ETHEREUM_RPC_URL"],
                firoRpcUrl = env["FIRO_RPC_URL"]?.trimEnd('/'),
                firoRpcUsername = env["FIRO_RPC_USERNAME"],
                firoRpcPassword = env["FIRO_RPC_PASSWORD"],
                parano1dRpcUrl = env["PARANO1D_RPC_URL"]?.trimEnd('/'),
                parano1dRpcToken = env["PARANO1D_RPC_TOKEN"],
                parano1dWalletRpcUrl = env["PARANO1D_WALLET_RPC_URL"]?.trimEnd('/'),
                parano1dWalletRpcToken = env["PARANO1D_WALLET_RPC_TOKEN"],
                tronTokenContracts = contracts(env["TRON_TOKEN_CONTRACTS"]),
                ethereumTokenContracts = contracts(env["ETHEREUM_TOKEN_CONTRACTS"]),
                ergoAssetId = env["ERGO_ASSET_ID"],
            )
            val vaultIds = env["ROSEN_VAULT_IDS"]?.takeIf { it.isNotBlank() }
                ?.split(',')?.map(String::trim)?.filter(String::isNotEmpty) ?: listOf(required("ROSEN_VAULT_ID"))
            return ServiceConfig(
                descriptorFile = File(required("ROSEN_DESCRIPTOR")),
                ergoNodeUrl = required("ERGO_NODE_URL").trimEnd('/'),
                ergoNodeApiKey = env["ERGO_NODE_API_KEY"],
                jdbcUrl = required("POSTGRES_JDBC_URL"),
                jdbcUser = required("POSTGRES_USER"),
                jdbcPassword = required("POSTGRES_PASSWORD"),
                vaultIds = vaultIds,
                sourcePoolId = required("ROSEN_SOURCE_POOL_ID"),
                destinationPoolId = required("ROSEN_DESTINATION_POOL_ID"),
                ownerKeystoreFile = File(required("ROSEN_OWNER_KEYSTORE_FILE")),
                ownerKeystorePass = required("ROSEN_OWNER_KEYSTORE_PASS"),
                nostrKeystoreFile = File(required("NOSTR_KEYSTORE_FILE")),
                nostrKeystorePass = required("NOSTR_KEYSTORE_PASS"),
                relayUrls = required("NOSTR_RELAYS").split(',').map(String::trim).filter(String::isNotEmpty),
                httpHost = env["SERVICE_HTTP_HOST"] ?: "127.0.0.1",
                httpPort = env["SERVICE_HTTP_PORT"]?.toIntOrNull() ?: 9080,
                readToken = required("SERVICE_READ_TOKEN"),
                writeToken = required("SERVICE_WRITE_TOKEN"),
                quotePairs = pairs,
                configuredDeposits = deposits(env["SERVICE_DEPOSIT_ADDRESSES"]),
                evidence = evidence,
                chainStartHeight = required("CHAIN_START_HEIGHT").toInt(),
                snapshotIntervalBlocks = env["CHAIN_SNAPSHOT_INTERVAL_BLOCKS"]?.toIntOrNull() ?: 100,
                syncPollMs = env["CHAIN_SYNC_POLL_MS"]?.toLongOrNull() ?: 2_000,
                workPollMs = env["SERVICE_WORK_POLL_MS"]?.toLongOrNull() ?: 5_000,
            )
        }

        private fun quotePairs(encoded: String): List<QuotePairPolicy> = encoded.split(';').filter { it.isNotBlank() }.map { entry ->
            val p = entry.split(':')
            require(p.size == 9) { "SERVICE_QUOTE_PAIRS entries require nine colon-separated fields" }
            listOf(p[1], p[3]).forEach { require(it.length == 64 && runCatching { it.hexToBytes() }.isSuccess) { "quote asset ids must be 32-byte hex" } }
            QuotePairPolicy(p[0].toInt(), p[1], p[2].toInt(), p[3], p[4].toLong(), p[5].toLong(), p[6].toLong(), p[7].toLong(), p[8].toLong())
        }

        private fun deposits(encoded: String?): Map<Int, String> = encoded.orEmpty().split(',').filter { it.isNotBlank() }.associate {
            val parts = it.split(':', limit = 2)
            require(parts.size == 2 && parts[0].toIntOrNull() != null && parts[1].isNotBlank()) { "SERVICE_DEPOSIT_ADDRESSES requires chainId:address entries" }
            parts[0].toInt() to parts[1]
        }

        private fun contracts(encoded: String?): Map<String, String> = encoded.orEmpty().split(',').filter { it.isNotBlank() }.associate {
            val parts = it.split(':', limit = 2)
            require(parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) { "token contracts require assetId:contract entries" }
            parts[0] to parts[1]
        }
    }
}
