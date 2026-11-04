package p2pgate.monero.verifier

import p2pgate.monero.Network

/** Where the poster reads the live oracle box and funding boxes. */
enum class ErgoChainSource { EXPLORER, NODE }

/**
 * Verifier configuration (`phase-1-monero-oracle.md` §4.1): environment-driven,
 * no secrets in files. Every variable except `CONFIRMATIONS_DEFAULT` and
 * `VERIFIER_PORT` is required; a missing or malformed one fails fast at startup
 * naming the variable.
 */
class Config(
    val moneroNetwork: Network,
    val moneroDaemonUrl: String,
    val moneroWalletRpcUrl: String,
    val ergoNodeUrl: String,
    val ergoExplorerUrl: String,
    val oracleKeystoreFile: String,
    val oracleKeystorePass: String,
    val oracleBoxId: String,
    val oracleErgoTreeHex: String,
    val oracleNftId: String,
    val confirmationsDefault: Int = DEFAULT_CONFIRMATIONS,
    val watchToken: String,
    val port: Int = DEFAULT_PORT,
    /** The oracle box's nominal value the poster tops up to — must match the deployed box (deploy `--box-value`). */
    val oracleBoxNanoErg: Long = Poster.NOMINAL_BOX_VALUE_NANO_ERG,
    /**
     * Box lookup source. `EXPLORER` keeps the phase-1 behaviour
     * (`/api/v1/boxes/...`); `NODE` uses the Ergo node's
     * `/blockchain/box/unspent/...` endpoints, so a node-only deployment has
     * no explorer dependency.
     */
    val ergoChainSource: ErgoChainSource = ErgoChainSource.EXPLORER,
) {

    init {
        require(oracleBoxId.length == 64 && oracleBoxId.all { it in HEX }) {
            "ORACLE_BOX_ID must be 64 lowercase/uppercase hex chars"
        }
        require(oracleNftId.length == 64 && oracleNftId.all { it in HEX }) {
            "ORACLE_NFT_ID must be 64 hex chars"
        }
        require(oracleErgoTreeHex.isNotEmpty() && oracleErgoTreeHex.length % 2 == 0 && oracleErgoTreeHex.all { it in HEX }) {
            "ORACLE_ERGO_TREE_HEX must be non-empty even-length hex"
        }
        require(confirmationsDefault > 0) { "CONFIRMATIONS_DEFAULT must be positive" }
        require(watchToken.isNotEmpty()) { "WATCH_TOKEN must not be empty" }
        require(port in 1..65535) { "VERIFIER_PORT out of range: $port" }
        require(oracleBoxNanoErg >= Poster.MIN_CHANGE_NANO_ERG) {
            "ORACLE_BOX_NANO_ERG must be at least ${Poster.MIN_CHANGE_NANO_ERG}"
        }
    }

    companion object {
        const val DEFAULT_CONFIRMATIONS = 10
        const val DEFAULT_PORT = 8080
        private const val HEX = "0123456789abcdefABCDEF"

        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun required(name: String): String =
                env[name]?.takeIf { it.isNotBlank() }
                    ?: throw IllegalArgumentException("required environment variable $name is not set")

            val network = when (required("MONERO_NETWORK").lowercase()) {
                "mainnet" -> Network.MAINNET
                "stagenet" -> Network.STAGENET
                "testnet" -> Network.TESTNET
                else -> throw IllegalArgumentException("MONERO_NETWORK must be mainnet, stagenet or testnet")
            }
            val chainSource = when ((env["ERGO_CHAIN_SOURCE"] ?: "explorer").lowercase()) {
                "explorer" -> ErgoChainSource.EXPLORER
                "node" -> ErgoChainSource.NODE
                else -> throw IllegalArgumentException("ERGO_CHAIN_SOURCE must be explorer or node")
            }
            val nodeUrl = required("ERGO_NODE_URL").trimEnd('/')
            val explorerUrl = env["ERGO_EXPLORER_URL"]?.trimEnd('/')?.takeIf { it.isNotBlank() }
            if (chainSource == ErgoChainSource.EXPLORER && explorerUrl == null) {
                throw IllegalArgumentException(
                    "required environment variable ERGO_EXPLORER_URL is not set " +
                        "(or set ERGO_CHAIN_SOURCE=node to use the node for box lookup)",
                )
            }
            return Config(
                moneroNetwork = network,
                moneroDaemonUrl = required("MONERO_DAEMON_URL").trimEnd('/'),
                moneroWalletRpcUrl = required("MONERO_WALLET_RPC_URL").trimEnd('/'),
                ergoNodeUrl = nodeUrl,
                ergoExplorerUrl = explorerUrl ?: nodeUrl,
                oracleKeystoreFile = required("ORACLE_KEYSTORE_FILE"),
                oracleKeystorePass = required("ORACLE_KEYSTORE_PASS"),
                oracleBoxId = required("ORACLE_BOX_ID"),
                oracleErgoTreeHex = required("ORACLE_ERGO_TREE_HEX"),
                oracleNftId = required("ORACLE_NFT_ID"),
                confirmationsDefault = env["CONFIRMATIONS_DEFAULT"]?.toIntOrNull()
                    ?: DEFAULT_CONFIRMATIONS,
                watchToken = required("WATCH_TOKEN"),
                port = env["VERIFIER_PORT"]?.toIntOrNull() ?: DEFAULT_PORT,
                oracleBoxNanoErg = env["ORACLE_BOX_NANO_ERG"]?.toLongOrNull()
                    ?: Poster.NOMINAL_BOX_VALUE_NANO_ERG,
                ergoChainSource = chainSource,
            )
        }
    }
}
