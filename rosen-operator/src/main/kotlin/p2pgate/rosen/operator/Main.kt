package p2pgate.rosen.operator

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
import p2pgate.monero.verifier.*
import p2pgate.rosen.connector.monero.MoneroEvidenceConnector
import p2pgate.rosen.connector.bitcoin.BitcoinCoreRpc
import p2pgate.rosen.connector.bitcoin.BitcoinEvidenceConnector
import p2pgate.rosen.connector.ergo.ErgoEvidenceConnector
import p2pgate.rosen.connector.ergo.RosenNodeEvidenceRpc
import p2pgate.rosen.connector.tron.TronEvidenceConnector
import p2pgate.rosen.connector.tron.TronHttpRpc
import p2pgate.rosen.connector.ethereum.EthereumEvidenceConnector
import p2pgate.rosen.connector.ethereum.EthereumHttpRpc
import p2pgate.rosen.connector.firo.FiroCoreRpc
import p2pgate.rosen.connector.firo.FiroEvidenceConnector
import p2pgate.rosen.connector.parano1d.Parano1dCoreRpc
import p2pgate.rosen.connector.parano1d.Parano1dEvidenceConnector
import p2pgate.rosen.evidence.*
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.KtorRelayTransport
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger
import p2pgate.rosen.trace.PostgresTraceStore
import sigmastate.crypto.DLogProtocol

fun main() = runBlocking<Unit> {
    val config = OperatorConfig.fromEnv()
    val loaded = config.deployment()
    val resources = mutableListOf<AutoCloseable>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val properties = Properties().apply {
            setProperty("user", config.jdbcUser)
            setProperty("password", config.jdbcPassword)
        }
        val store = PostgresOperatorStore(config.jdbcUrl, properties).also(resources::add)
        val safety = PostgresSafetyStore(config.jdbcUrl, properties).also(resources::add)
        val watchStore = PostgresEvidenceWatchStore(config.jdbcUrl, properties).also(resources::add)
        val traces = PostgresTraceStore(config.jdbcUrl, properties).also(resources::add)
        val traceSink = TraceSink { record -> traces.record(record) }
        val node = RosenErgoNode(config.ergoNodeUrl, config.ergoNodeApiKey).also(resources::add)
        val chain = RosenNodeChainGateway(node)
        val indexer = RosenIndexer(loaded.manifest)
        val runtime = OperatorRuntimeState(
            loaded.deploymentIdHex, config.poolId, config.operatorIndex, config.roles,
            config.readOnly, relaysRequired = config.relayUrls.size,
        ).apply { databaseUp = true }
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val query = OperatorQueryService(indexer, store, runtime, watchStore, traces)
        val operatorSecret = BigInteger(1, Keystore.readSecret(config.operatorKeystoreFile, config.operatorKeystorePass.toCharArray()))
        val nostrSecret = BigInteger(1, Keystore.readSecret(config.nostrKeystoreFile, config.nostrKeystorePass.toCharArray()))
        val operatorKey = RosenSchnorr.publicKey(operatorSecret)
        val networkType = if (loaded.network.equals("mainnet", true)) NetworkType.MAINNET else NetworkType.TESTNET
        val dlog = DLogProtocol.DLogProverInput(operatorSecret)
        val fundingAddress = Address.fromSigmaBoolean(dlog.publicImage(), networkType)
        val fundingTree = SigmaBridge.p2pkTree(dlog.publicImage())
        val fundingHash = SigmaBridge.blake2b256(fundingTree.bytes()).toHex()
        val deploymentFundingTree = Address.create(loaded.fundingAddress).ergoAddress.script()
        val deploymentFundingHash = SigmaBridge.blake2b256(deploymentFundingTree.bytes()).toHex()
        val knownTrees = mapOf(fundingHash to fundingTree, deploymentFundingHash to deploymentFundingTree)
        val runtimeContracts = RosenRuntimeContracts(loaded.manifest, loaded.network)
        val adapter = runtimeContracts.adapter(knownTrees)
        val outbox = ActionOutbox(store, config.approvalExpirySeconds)
        val executor = AppkitTransactionExecutor.create(
            outbox, store, adapter, loaded.network, fundingAddress.ergoAddress, node, operatorSecret,
            additionalTrees = additionalTrees@{ action ->
                if (action.type != OperatorActionType.DISSOLVE_POOL) return@additionalTrees emptyMap()
                val tracker = action.transaction.inputs[0]
                val operatorTrees = tracker.byteLists(4).associate { key ->
                    val tree = SigmaBridge.p2pkTree(key)
                    SigmaBridge.blake2b256(tree.bytes()).toHex() to tree
                }
                val recipientHash = tracker.bytes(7).toHex()
                val recipientTree = knownTrees[recipientHash] ?: error("missing ErgoTree for dissolution recipient $recipientHash")
                operatorTrees + (recipientHash to recipientTree)
            },
        )
        val httpClient = HttpClient(CIO)
        val moneroDaemon = config.evidence.moneroDaemonUrl?.let { HttpMoneroDaemonRpc(it, httpClient) }
        val moneroWallet = config.evidence.moneroWalletRpcUrl?.let { HttpMoneroWalletRpc(it, httpClient) }
        val avlRegistry = PoolAvlRegistry(loaded.manifest)
        val synchronizer = ChainSynchronizer(indexer, store, chain, config.chainStartHeight, config.snapshotIntervalBlocks, avlRegistry)
        val initialStatus = synchronizer.syncOnce()
        runtime.chainHeight = initialStatus.height
        runtime.nodeHeight = initialStatus.nodeHeight
        runtime.ergoNodeUp = true
        runtime.poolDissolved = config.poolId in indexer.dissolvedPools
        val attestation = if (OperatorRole.ATTESTATION in config.roles && !runtime.poolDissolved) {
            AttestationOperator(indexer, safety, config.poolId.hexToBytes(), config.operatorIndex, operatorSecret, traceSink)
        } else null
        val paymentSigner = if (config.roles.any { it != OperatorRole.ATTESTATION } && !runtime.poolDissolved) {
            PaymentOperator(indexer, safety, config.poolId.hexToBytes(), config.operatorIndex, operatorSecret, traceSink)
        } else null
        val moneroNetwork = when (config.evidence.network("monero").lowercase()) {
            "mainnet" -> Network.MAINNET
            "stagenet" -> Network.STAGENET
            "testnet" -> Network.TESTNET
            else -> error("unsupported Monero network")
        }
        val connectors = if (paymentSigner == null) emptyList() else config.evidence.connectors.map { chain ->
            when (chain) {
                "monero" -> MoneroEvidenceConnector(
                    config.evidence.wireChainId(chain), indexer, watchStore,
                    moneroDaemon ?: error("Monero daemon is not configured"), moneroWallet ?: error("Monero wallet is not configured"),
                    paymentSigner, moneroNetwork, config.evidence.confirmations(chain), Slf4jEventLog("rosen-operator"),
                )
                "bitcoin" -> BitcoinEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), BitcoinCoreRpc(config.evidence.bitcoinRpcUrl!!, httpClient),
                )
                "ergo" -> ErgoEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), RosenNodeEvidenceRpc(node), config.evidence.ergoAssetId?.hexToBytes() ?: ByteArray(32),
                )
                "tron" -> TronEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), TronHttpRpc(config.evidence.tronRpcUrl!!, httpClient),
                    tokenContracts = config.evidence.tronTokenContracts,
                )
                "ethereum" -> EthereumEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), EthereumHttpRpc(config.evidence.ethereumRpcUrl!!, httpClient),
                    tokenContracts = config.evidence.ethereumTokenContracts,
                )
                "firo" -> FiroEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), FiroCoreRpc(
                        config.evidence.firoRpcUrl!!, httpClient,
                        JsonRpcAuthorization.basic(config.evidence.firoRpcUsername, config.evidence.firoRpcPassword),
                    ),
                )
                "parano1d" -> Parano1dEvidenceConnector(
                    config.evidence.wireChainId(chain), config.evidence.network(chain), indexer, watchStore, paymentSigner,
                    config.evidence.confirmations(chain), Parano1dCoreRpc(
                        config.evidence.parano1dRpcUrl!!, httpClient, JsonRpcAuthorization.bearer(config.evidence.parano1dRpcToken),
                    ),
                )
                else -> error("unsupported evidence connector $chain")
            }
        }
        val evidenceCoordinator = EvidenceCoordinator(connectors, watchStore, loaded.manifest.disputeMinNanoErg)
        val evidence = EvidencePolicy { dealId, digest -> evidenceCoordinator.requireCurrent(dealId, digest) }
        val funding = NodeFundingProvider(chain, fundingAddress.toString())
        val transactionFactory = DefaultControlTransactionFactory(
            indexer, config.poolId, config.operatorIndex, funding, evidence, avlRegistry, operatorSecret,
        )
        val control = if (config.mcpControlEnabled) {
            OperatorControlService(
                store, outbox, ControlApprovalService(store, config.approvalExpirySeconds), transactionFactory,
                executor, query,
            )
        } else DisabledMcpControlPlane()
        lateinit var nostrWorker: OperatorNostrWorker
        val relays = config.relayUrls.map { KtorRelayTransport(it, nostrSecret).also(resources::add) }
        val gateway = NostrGateway(relays, traceSink = traceSink) { _, event -> nostrWorker.onEvent(event) }
        val messenger = PrivateNostrMessenger(gateway, nostrSecret)
        nostrWorker = OperatorNostrWorker(relays, gateway, messenger, nostrSecret, store, runtime, indexer, attestation, evidenceCoordinator)
        val daemon = OperatorDaemon(
            config, indexer, store, runtime, synchronizer, node, nostrWorker, watchStore, evidenceCoordinator,
            transactionFactory, outbox, executor, operatorKey,
        )
        daemon.initialize()
        daemon.start(scope)
        val mcp = McpServer(query, control, config.mcpReadToken, config.mcpControlToken, config.mcpControlEnabled, metrics)
        embeddedServer(Netty, host = config.httpHost, port = config.httpPort) {
            operatorMonitoringApi(query, config.mcpReadToken, metrics)
            mcpApi(mcp)
        }.start(wait = true)
    } finally {
        scope.cancel()
        resources.asReversed().forEach { resource -> runCatching { resource.close() } }
    }
}
