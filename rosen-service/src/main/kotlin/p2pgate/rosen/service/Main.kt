package p2pgate.rosen.service

import java.math.BigInteger
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import org.ergoplatform.appkit.Address
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.Network
import p2pgate.monero.verifier.EventLog
import p2pgate.monero.verifier.HttpMoneroDaemonRpc
import p2pgate.monero.verifier.HttpMoneroWalletRpc
import p2pgate.monero.verifier.Keystore
import p2pgate.monero.verifier.Slf4jEventLog
import p2pgate.rosen.connector.bitcoin.BitcoinCoreRpc
import p2pgate.rosen.connector.bitcoin.BitcoinEvidenceConnector
import p2pgate.rosen.connector.ergo.ErgoEvidenceConnector
import p2pgate.rosen.connector.ergo.RosenNodeEvidenceRpc
import p2pgate.rosen.connector.ethereum.EthereumEvidenceConnector
import p2pgate.rosen.connector.ethereum.EthereumHttpRpc
import p2pgate.rosen.connector.firo.FiroCoreRpc
import p2pgate.rosen.connector.firo.FiroEvidenceConnector
import p2pgate.rosen.connector.monero.MoneroEvidenceConnector
import p2pgate.rosen.connector.parano1d.Parano1dCoreRpc
import p2pgate.rosen.connector.parano1d.Parano1dEvidenceConnector
import p2pgate.rosen.connector.tron.TronEvidenceConnector
import p2pgate.rosen.connector.tron.TronHttpRpc
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.JsonRpcAuthorization
import p2pgate.rosen.evidence.PostgresEvidenceWatchStore
import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.CompositeAvlRegistry
import p2pgate.rosen.offchain.OperatorResult
import p2pgate.rosen.offchain.PoolAvlRegistry
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenNodeChainGateway
import p2pgate.rosen.offchain.RosenPaymentSigner
import p2pgate.rosen.offchain.RosenRuntimeContracts
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.VaultAvlRegistry
import p2pgate.rosen.offchain.nostr.KtorRelayTransport
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.toHex
import p2pgate.rosen.trace.PostgresTraceStore
import p2pgate.rosen.offchain.TraceSink
import sigmastate.crypto.DLogProtocol

fun main() = runBlocking<Unit> {
    val config = ServiceConfig.fromEnv()
    val descriptor = config.deployment()
    val manifest = descriptor.deploymentManifest()
    val resources = mutableListOf<AutoCloseable>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val properties = Properties().apply {
            setProperty("user", config.jdbcUser)
            setProperty("password", config.jdbcPassword)
        }
        val store = PostgresServiceStore(config.jdbcUrl, properties).also(resources::add)
        val watchStore = PostgresEvidenceWatchStore(config.jdbcUrl, properties).also(resources::add)
        val traces = PostgresTraceStore(config.jdbcUrl, properties).also(resources::add)
        val traceSink = TraceSink { record -> traces.record(record) }
        val node = RosenErgoNode(config.ergoNodeUrl, config.ergoNodeApiKey).also(resources::add)
        val chain = RosenNodeChainGateway(node)
        val indexer = RosenIndexer(manifest)
        val ownerSecret = BigInteger(1, Keystore.readSecret(config.ownerKeystoreFile, config.ownerKeystorePass.toCharArray()))
        val nostrSecret = BigInteger(1, Keystore.readSecret(config.nostrKeystoreFile, config.nostrKeystorePass.toCharArray()))
        require(RosenSchnorr.publicKey(ownerSecret).toHex() == descriptor.vault.ownerPublicKey) { "owner key does not match vault R4" }
        val networkType = if (descriptor.network.equals("mainnet", true)) NetworkType.MAINNET else NetworkType.TESTNET
        val dlog = DLogProtocol.DLogProverInput(ownerSecret)
        val fundingAddress = Address.fromSigmaBoolean(dlog.publicImage(), networkType)
        val fundingTree = SigmaBridge.p2pkTree(dlog.publicImage())
        val contracts = RosenRuntimeContracts(manifest, descriptor.network)
        val poolAvl = PoolAvlRegistry(manifest)
        val vaultAvl = VaultAvlRegistry(manifest)
        val synchronizer = ChainSynchronizer(
            indexer, store, chain, config.chainStartHeight, config.snapshotIntervalBlocks, CompositeAvlRegistry(poolAvl, vaultAvl),
        )
        val runtime = ServiceRuntimeState(config.relayUrls.size, if (config.sourcePoolId == config.destinationPoolId) 8 else 16)
        val httpClient = HttpClient(CIO)
        resources += AutoCloseable { httpClient.close() }
        val moneroDaemon = config.evidence.moneroDaemonUrl?.let { HttpMoneroDaemonRpc(it, httpClient) }
        val moneroWallet = config.evidence.moneroWalletRpcUrl?.let { HttpMoneroWalletRpc(it, httpClient) }
        val firoRpc = config.evidence.firoRpcUrl?.let {
            FiroCoreRpc(it, httpClient, JsonRpcAuthorization.basic(config.evidence.firoRpcUsername, config.evidence.firoRpcPassword))
        }
        val parano1dRpc = config.evidence.parano1dRpcUrl?.let {
            Parano1dCoreRpc(it, httpClient, JsonRpcAuthorization.bearer(config.evidence.parano1dRpcToken))
        }
        val parano1dWallet = config.evidence.parano1dWalletRpcUrl?.let {
            Parano1dCoreRpc(it, httpClient, JsonRpcAuthorization.bearer(config.evidence.parano1dWalletRpcToken))
        }
        val readOnlySigner = RosenPaymentSigner { OperatorResult.Rejected("read_only_collector") }
        val connectors = config.evidence.connectors.map { connector ->
            when (connector) {
                "monero" -> MoneroEvidenceConnector(
                    config.evidence.wireChainId(connector), indexer, watchStore,
                    moneroDaemon ?: error("Monero daemon is not configured"), moneroWallet ?: error("Monero wallet is not configured"),
                    readOnlySigner, moneroNetwork(config.evidence.network(connector)), config.evidence.confirmations(connector), Slf4jEventLog("rosen-service"),
                )
                "bitcoin" -> BitcoinEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), BitcoinCoreRpc(config.evidence.bitcoinRpcUrl ?: error("Bitcoin RPC is not configured"), httpClient),
                )
                "ergo" -> ErgoEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), RosenNodeEvidenceRpc(node), config.evidence.ergoAssetId?.hexToBytes() ?: ByteArray(32),
                )
                "tron" -> TronEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), TronHttpRpc(config.evidence.tronRpcUrl ?: error("Tron RPC is not configured"), httpClient),
                    tokenContracts = config.evidence.tronTokenContracts,
                )
                "ethereum" -> EthereumEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), EthereumHttpRpc(config.evidence.ethereumRpcUrl ?: error("Ethereum RPC is not configured"), httpClient),
                    tokenContracts = config.evidence.ethereumTokenContracts,
                )
                "firo" -> FiroEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), firoRpc ?: error("Firo RPC is not configured"),
                )
                "parano1d" -> Parano1dEvidenceConnector(
                    config.evidence.wireChainId(connector), config.evidence.network(connector), indexer, watchStore, readOnlySigner,
                    config.evidence.confirmations(connector), parano1dRpc ?: error("Parano1d RPC is not configured"),
                )
                else -> error("unsupported evidence connector $connector")
            }
        }
        val evidence = EvidenceCoordinator(connectors, watchStore, manifest.disputeMinNanoErg)
        val funding = NodeServiceFundingProvider(node, chain, fundingAddress.toString())
        val executor = AppkitServiceTransactionExecutor(store, contracts, descriptor.network, fundingTree, node, ownerSecret, indexer)
        val planner = ServiceActionPlanner(store, indexer, poolAvl, vaultAvl, funding, executor, evidence)
        val relays = config.relayUrls.map { KtorRelayTransport(it, nostrSecret).also(resources::add) }
        lateinit var nostr: ServiceNostrWorker
        val gateway = NostrGateway(relays, traceSink = traceSink, actor = "rosen-service") { _, event -> nostr.onEvent(event) }
        nostr = ServiceNostrWorker(
            relays, gateway, nostrSecret, ownerSecret, store, indexer, runtime,
            onPreDealReady = { planner.commitReady(it) },
            onPaymentReady = { dealId, kind, digest, height -> planner.paymentReady(dealId, kind, digest, height) },
        )
        val orchestrator = DefaultServiceOrchestrator(store, indexer, nostr, evidence, planner)
        val addressProvider = DefaultAddressProvider(
            config.evidence.wireChainIds.entries.associate { it.value to it.key }, moneroNetwork(config.evidence.network("monero")), moneroWallet,
            config.evidence.bitcoinRpcUrl?.let { BitcoinCoreRpc(it, httpClient) }, config.configuredDeposits,
            firoRpc = firoRpc, parano1dRpc = parano1dRpc, parano1dWallet = parano1dWallet,
        )
        val quotePolicy = StaticQuotePolicy(config.quotePairs)
        val application = RosenServiceApplication(
            manifest, descriptor.network, config.vaultIds, config.sourcePoolId, config.destinationPoolId,
            ownerSecret, nostrSecret, config.relayUrls, store, indexer, quotePolicy, addressProvider, orchestrator, runtime,
        )
        val handler = ServiceRequestHandler(application, store, ownerSecret)
        val daemon = ServiceDaemon(config, store, indexer, synchronizer, runtime, nostr, orchestrator, planner, quotePolicy)
        daemon.initialize()
        daemon.start(scope)
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val mcp = ServiceMcpServer(application, handler, config.readToken, config.writeToken, metrics)
        embeddedServer(Netty, host = config.httpHost, port = config.httpPort) {
            serviceHttpApi(application, handler, runtime, config.readToken, config.writeToken, metrics)
            serviceMcpApi(mcp)
        }.start(wait = true)
    } finally {
        scope.cancel()
        resources.asReversed().forEach { resource -> runCatching { resource.close() } }
    }
}

private fun moneroNetwork(network: String): Network = when (network.lowercase()) {
    "mainnet" -> Network.MAINNET
    "stagenet" -> Network.STAGENET
    "testnet" -> Network.TESTNET
    else -> error("unsupported Monero network")
}
