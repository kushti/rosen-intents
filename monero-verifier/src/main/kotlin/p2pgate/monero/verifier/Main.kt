package p2pgate.monero.verifier

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.ergoplatform.appkit.Address
import sigmastate.crypto.DLogProtocol
import java.io.File
import java.math.BigInteger

/**
 * Wires the verifier from [Config.fromEnv] and serves the API
 * (`phase-1-monero-oracle.md` §4.1/§4.6). The oracle secret leaves the keystore
 * exactly once, in memory, at startup; the passphrase arrives via
 * `ORACLE_KEYSTORE_PASS`, never a file.
 */
fun main() {
    val config = Config.fromEnv()
    val log = Slf4jEventLog("monero-verifier")

    val client = HttpClient(CIO)
    val daemon = HttpMoneroDaemonRpc(config.moneroDaemonUrl, client)
    val wallet = HttpMoneroWalletRpc(config.moneroWalletRpcUrl, client)

    val secret = Keystore.readSecret(File(config.oracleKeystoreFile), config.oracleKeystorePass.toCharArray())
    val fundingAddress = Address.fromSigmaBoolean(
        DLogProtocol.DLogProverInput(BigInteger(1, secret)).publicImage(),
        Poster.NETWORK_TYPE,
    ).toString()

    val store = InMemoryWatchStore()
    val chain: ErgoChain = when (config.ergoChainSource) {
        ErgoChainSource.EXPLORER -> ExplorerErgoChain(config, fundingAddress, client)
        ErgoChainSource.NODE -> NodeErgoChain(config, fundingAddress, client)
    }
    val poster = Poster(config.oracleErgoTreeHex, config.oracleNftId, chain, secret, log, nominalBoxValue = config.oracleBoxNanoErg)
    val pipeline = Pipeline(config, store, daemon, wallet, poster, log)
    val reorgWatcher = ReorgWatcher(daemon, store, log)
    val healthProbe = HealthProbe(daemon, wallet, store)

    val scope = CoroutineScope(Dispatchers.Default)
    scope.launch {
        while (true) {
            runCatching { reorgWatcher.checkOnce() }
                .onFailure { log.warn("reorg check failed: ${it.message}") }
            delay(REORG_POLL_MS)
        }
    }
    scope.launch {
        while (true) {
            runCatching { poster.sweep() }
            delay(SWEEP_POLL_MS)
        }
    }

    log.info("monero-verifier starting on port ${config.port} network=${config.moneroNetwork}")
    embeddedServer(Netty, port = config.port) {
        verifierApi(pipeline, store, config, healthProbe)
    }.start(wait = true)
}

private const val REORG_POLL_MS = 60_000L
private const val SWEEP_POLL_MS = 30_000L
