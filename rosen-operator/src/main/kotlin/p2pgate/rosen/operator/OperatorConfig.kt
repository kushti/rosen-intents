package p2pgate.rosen.operator

import java.io.File
import p2pgate.rosen.offchain.DeploymentManifest
import p2pgate.rosen.offchain.RosenCanaryDescriptor
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.toHex
import kotlinx.serialization.json.Json

enum class OperatorRole { ATTESTATION, SOURCE, DESTINATION }

data class EvidenceSettings(
    val connectors: Set<String> = setOf("monero"),
    val wireChainIds: Map<String, Int> = mapOf("monero" to 1, "bitcoin" to 3, "ergo" to 4, "tron" to 5, "ethereum" to 6, "firo" to 7, "parano1d" to 8),
    val networks: Map<String, String> = emptyMap(),
    val confirmations: Map<String, Int> = emptyMap(),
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
    val tronTokenContracts: Map<String, String> = emptyMap(),
    val ethereumTokenContracts: Map<String, String> = emptyMap(),
    val ergoAssetId: String? = null,
    val requireEndpoints: Boolean = true,
) {
    init {
        require(ergoAssetId?.let { id -> id.length == 64 && runCatching { id.hexToBytes() }.isSuccess } != false) {
            "ERGO_ASSET_ID must be 32-byte lowercase hex"
        }
        require((firoRpcUsername == null) == (firoRpcPassword == null)) {
            "FIRO_RPC_USERNAME and FIRO_RPC_PASSWORD must be configured together"
        }
        val known = setOf("monero", "bitcoin", "ergo", "tron", "ethereum", "firo", "parano1d")
        require(connectors.isNotEmpty() && connectors.all { it in known }) { "unsupported EVIDENCE_CONNECTORS" }
        if (requireEndpoints) connectors.forEach { chain ->
            require((wireChainIds[chain] ?: -1) >= 0) { "missing wire chain id for $chain" }
            require((confirmations[chain] ?: defaultConnectorConfirmations(chain)) > 0) { "confirmations must be positive for $chain" }
            when (chain) {
                "monero" -> {
                    require(!moneroDaemonUrl.isNullOrBlank()) { "MONERO_DAEMON_URL is required for Monero connector" }
                    require(!moneroWalletRpcUrl.isNullOrBlank()) { "MONERO_WALLET_RPC_URL is required for Monero connector" }
                }
                "bitcoin" -> require(!bitcoinRpcUrl.isNullOrBlank()) { "BITCOIN_RPC_URL is required for Bitcoin connector" }
                "tron" -> require(!tronRpcUrl.isNullOrBlank()) { "TRON_RPC_URL is required for Tron connector" }
                "ethereum" -> require(!ethereumRpcUrl.isNullOrBlank()) { "ETHEREUM_RPC_URL is required for Ethereum connector" }
                "firo" -> require(!firoRpcUrl.isNullOrBlank()) { "FIRO_RPC_URL is required for Firo connector" }
                "parano1d" -> require(!parano1dRpcUrl.isNullOrBlank()) { "PARANO1D_RPC_URL is required for Parano1d connector" }
            }
        }
    }

    fun wireChainId(chain: String): Int = wireChainIds.getValue(chain)
    fun network(chain: String): String = networks[chain] ?: "mainnet"
    fun confirmations(chain: String): Int = confirmations[chain] ?: defaultConnectorConfirmations(chain)
}

private fun defaultConnectorConfirmations(chain: String): Int = if (chain == "parano1d") 18 else 10

class OperatorConfig(
    val descriptorFile: File,
    val ergoNodeUrl: String,
    val ergoNodeApiKey: String?,
    val jdbcUrl: String,
    val jdbcUser: String,
    val jdbcPassword: String,
    val poolId: String,
    val operatorIndex: Int,
    val roles: Set<OperatorRole>,
    val operatorKeystoreFile: File,
    val operatorKeystorePass: String,
    val nostrKeystoreFile: File,
    val nostrKeystorePass: String,
    val relayUrls: List<String>,
    val evidence: EvidenceSettings,
    val httpHost: String,
    val httpPort: Int,
    val mcpReadToken: String,
    val mcpControlEnabled: Boolean,
    val mcpControlToken: String?,
    val readOnly: Boolean,
    val approvalExpirySeconds: Long,
    val syncPollMs: Long,
    val evidencePollMs: Long,
    val snapshotIntervalBlocks: Int,
    val chainStartHeight: Int,
) {
    init {
        require(ergoNodeUrl.isNotBlank()) { "ERGO_NODE_URL is required" }
        require(jdbcUrl.startsWith("jdbc:postgresql:")) { "POSTGRES_JDBC_URL must be a PostgreSQL JDBC URL" }
        require(poolId.length == 64 && runCatching { poolId.hexToBytes() }.isSuccess) { "ROSEN_POOL_ID must be 32-byte lowercase hex" }
        require(operatorIndex in 0..7) { "ROSEN_OPERATOR_INDEX must be in 0..7" }
        require(roles.isNotEmpty()) { "ROSEN_ROLES must not be empty" }
        require(relayUrls.isNotEmpty() && relayUrls.all { it.startsWith("ws://") || it.startsWith("wss://") }) {
            "NOSTR_RELAYS must contain ws/wss URLs"
        }
        if (roles.any { it != OperatorRole.ATTESTATION }) {
            require(evidence.connectors.isNotEmpty()) { "at least one evidence connector is required for payment roles" }
        }
        require(httpPort in 1..65535) { "OPERATOR_HTTP_PORT must be in 1..65535" }
        require(mcpReadToken.length >= 32) { "MCP_READ_TOKEN must contain at least 32 characters" }
        require(!mcpControlEnabled || !mcpControlToken.isNullOrBlank() && mcpControlToken.length >= 32) {
            "MCP_CONTROL_TOKEN must contain at least 32 characters when control is enabled"
        }
        require(!readOnly || !mcpControlEnabled) { "read-only mode cannot enable MCP control" }
        require(approvalExpirySeconds in 30..3600) { "MCP_APPROVAL_EXPIRY_SECONDS must be in 30..3600" }
        require(syncPollMs >= 100 && evidencePollMs >= 100) { "worker polling intervals must be at least 100 ms" }
        require(snapshotIntervalBlocks > 0) { "CHAIN_SNAPSHOT_INTERVAL_BLOCKS must be positive" }
        require(chainStartHeight >= 0) { "CHAIN_START_HEIGHT must not be negative" }
    }

    fun deployment(): LoadedDeployment {
        val descriptor = Json.decodeFromString(RosenCanaryDescriptor.serializer(), descriptorFile.readText())
        descriptor.validate()
        require(descriptor.pools.any { it.poolNftId == poolId }) { "configured pool is absent from descriptor" }
        return LoadedDeployment(descriptor.deploymentManifest(), descriptor.network, descriptor.fundingAddress)
    }

    override fun toString(): String =
        "OperatorConfig(poolId=$poolId,operatorIndex=$operatorIndex,roles=$roles,http=$httpHost:$httpPort," +
            "readOnly=$readOnly,mcpControlEnabled=$mcpControlEnabled)"

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): OperatorConfig {
            fun required(name: String) = env[name]?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("required environment variable $name is not set")
            fun milliseconds(name: String, default: Long) = env[name]?.toLongOrNull() ?: default
            val roles = required("ROSEN_ROLES").split(',').map {
                when (it.trim().lowercase()) {
                    "attestation" -> OperatorRole.ATTESTATION
                    "source" -> OperatorRole.SOURCE
                    "destination" -> OperatorRole.DESTINATION
                    else -> throw IllegalArgumentException("unknown Rosen role $it")
                }
            }.toSet()
            val readOnly = env["OPERATOR_READ_ONLY"]?.toBooleanStrictOrNull() ?: false
            return OperatorConfig(
                descriptorFile = File(required("ROSEN_DESCRIPTOR")),
                ergoNodeUrl = required("ERGO_NODE_URL").trimEnd('/'),
                ergoNodeApiKey = env["ERGO_NODE_API_KEY"],
                jdbcUrl = required("POSTGRES_JDBC_URL"),
                jdbcUser = required("POSTGRES_USER"),
                jdbcPassword = required("POSTGRES_PASSWORD"),
                poolId = required("ROSEN_POOL_ID"),
                operatorIndex = required("ROSEN_OPERATOR_INDEX").toInt(),
                roles = roles,
                operatorKeystoreFile = File(required("ROSEN_OPERATOR_KEYSTORE_FILE")),
                operatorKeystorePass = required("ROSEN_OPERATOR_KEYSTORE_PASS"),
                nostrKeystoreFile = File(required("NOSTR_KEYSTORE_FILE")),
                nostrKeystorePass = required("NOSTR_KEYSTORE_PASS"),
                relayUrls = required("NOSTR_RELAYS").split(',').map(String::trim).filter(String::isNotEmpty),
                evidence = evidenceSettings(env, requireEndpoints = roles.any { it != OperatorRole.ATTESTATION }),
                httpHost = env["OPERATOR_HTTP_HOST"] ?: "127.0.0.1",
                httpPort = env["OPERATOR_HTTP_PORT"]?.toIntOrNull() ?: 9090,
                mcpReadToken = required("MCP_READ_TOKEN"),
                mcpControlEnabled = env["MCP_CONTROL_ENABLED"]?.toBooleanStrictOrNull() ?: false,
                mcpControlToken = env["MCP_CONTROL_TOKEN"],
                readOnly = readOnly,
                approvalExpirySeconds = env["MCP_APPROVAL_EXPIRY_SECONDS"]?.toLongOrNull() ?: 300L,
                syncPollMs = milliseconds("CHAIN_SYNC_POLL_MS", 2_000L),
                evidencePollMs = milliseconds("EVIDENCE_POLL_MS", 5_000L),
                snapshotIntervalBlocks = env["CHAIN_SNAPSHOT_INTERVAL_BLOCKS"]?.toIntOrNull() ?: 100,
                chainStartHeight = required("CHAIN_START_HEIGHT").toInt(),
            )
        }
    }
}

private fun evidenceSettings(env: Map<String, String>, requireEndpoints: Boolean): EvidenceSettings {
    val connectors = (env["EVIDENCE_CONNECTORS"] ?: "monero").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
    val defaultIds = mapOf("monero" to 1, "bitcoin" to 3, "ergo" to 4, "tron" to 5, "ethereum" to 6, "firo" to 7, "parano1d" to 8)
    val ids = defaultIds.mapValues { (chain, default) -> env["${chain.uppercase()}_WIRE_CHAIN_ID"]?.toIntOrNull() ?: default }
    val networks = connectors.associateWith { chain -> env["${chain.uppercase()}_NETWORK"] ?: "mainnet" }
    val confirmations = connectors.associateWith { chain -> env["${chain.uppercase()}_CONFIRMATIONS"]?.toIntOrNull() ?: defaultConnectorConfirmations(chain) }
    fun contracts(name: String): Map<String, String> = env[name].orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.associate {
        val parts = it.split(':', limit = 2)
        require(parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) { "$name must contain assetId:contract entries" }
        parts[0] to parts[1]
    }
    return EvidenceSettings(
        connectors = connectors,
        wireChainIds = ids,
        networks = networks,
        confirmations = confirmations,
        moneroDaemonUrl = env["MONERO_DAEMON_URL"]?.trimEnd('/'),
        moneroWalletRpcUrl = env["MONERO_WALLET_RPC_URL"]?.trimEnd('/'),
        bitcoinRpcUrl = env["BITCOIN_RPC_URL"]?.trimEnd('/'),
        tronRpcUrl = env["TRON_RPC_URL"]?.trimEnd('/'),
        ethereumRpcUrl = env["ETHEREUM_RPC_URL"]?.trimEnd('/'),
        firoRpcUrl = env["FIRO_RPC_URL"]?.trimEnd('/'),
        firoRpcUsername = env["FIRO_RPC_USERNAME"],
        firoRpcPassword = env["FIRO_RPC_PASSWORD"],
        parano1dRpcUrl = env["PARANO1D_RPC_URL"]?.trimEnd('/'),
        parano1dRpcToken = env["PARANO1D_RPC_TOKEN"],
        tronTokenContracts = contracts("TRON_TOKEN_CONTRACTS"),
        ethereumTokenContracts = contracts("ETHEREUM_TOKEN_CONTRACTS"),
        ergoAssetId = env["ERGO_ASSET_ID"]?.takeIf { it.isNotBlank() },
        requireEndpoints = requireEndpoints,
    )
}

data class LoadedDeployment(val manifest: DeploymentManifest, val network: String, val fundingAddress: String) {
    val deploymentIdHex: String get() = manifest.deploymentId.toHex()
}
