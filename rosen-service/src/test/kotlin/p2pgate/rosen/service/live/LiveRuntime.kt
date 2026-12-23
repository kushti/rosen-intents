package p2pgate.rosen.service.live

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import java.io.File
import java.math.BigInteger
import java.sql.DriverManager
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.ergoplatform.appkit.NetworkType
import p2pgate.contracts.SigmaBridge
import p2pgate.monero.Network
import p2pgate.monero.verifier.*
import p2pgate.rosen.connector.ergo.RosenNodeEvidenceRpc
import p2pgate.rosen.connector.ethereum.EthereumEvidenceConnector
import p2pgate.rosen.connector.ethereum.EthereumHttpRpc
import p2pgate.rosen.connector.monero.MoneroEvidenceConnector
import p2pgate.rosen.evidence.EvidenceCoordinator
import p2pgate.rosen.evidence.PostgresEvidenceWatchStore
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.*
import p2pgate.rosen.operator.*
import p2pgate.rosen.service.*
import p2pgate.rosen.trace.PostgresTraceStore
import sigmastate.crypto.DLogProtocol

class LiveRuntime(
    private val root: File,
    var deployment: LiveDeployment,
    private val jdbcUrl: String,
    var moneroDaemon: MoneroDaemonRpc,
    var moneroWallet: HttpMoneroWalletRpc,
    val sepoliaRpc: EthereumHttpRpc,
    private val ownerSecret: BigInteger,
    private val serviceSepoliaAddress: String,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val resources = mutableListOf<AutoCloseable>()
    private val httpClient = HttpClient(CIO) { install(ContentNegotiation) { json(Json { encodeDefaults = true }) } }
    private val descriptor = deployment.descriptor()
    private val manifest = descriptor.deploymentManifest()
    private val indexer = RosenIndexer(manifest)
    private val runtime = ServiceRuntimeState(2, 16)
    private lateinit var store: PostgresServiceStore
    private lateinit var synchronizer: ChainSynchronizer
    private lateinit var planner: ServiceActionPlanner
    private lateinit var orchestrator: DefaultServiceOrchestrator
    private lateinit var nostr: ServiceNostrWorker
    lateinit var application: RosenServiceApplication
    lateinit var handler: ServiceRequestHandler
    lateinit var apiUrl: String
    private var server: EmbeddedServer<*, *>? = null
    private val relays = listOf(LocalNostrRelay(), LocalNostrRelay()).also { resources += it }
    private val traceStore = PostgresTraceStore(jdbcUrl, dbProperties()).also { resources += it }
    private val traceSink = TraceSink { record -> traceStore.record(record) }
    private val contracts = RosenRuntimeContracts(manifest, "mainnet")
    lateinit var sepoliaWallet: SepoliaWallet
    private val fundingTree = SigmaBridge.p2pkTree(DLogProtocol.DLogProverInput(ownerSecret).publicImage())
    private val startHeight = runBlocking { deployment.nodeHeight().coerceAtLeast(1) }

    suspend fun start() {
        store = PostgresServiceStore(jdbcUrl, dbProperties()).also { resources += it }
        val poolAvl = PoolAvlRegistry(manifest)
        val vaultAvl = VaultAvlRegistry(manifest)
        synchronizer = ChainSynchronizer(indexer, store, RosenNodeChainGateway(deployment.node), startHeight, 10, CompositeAvlRegistry(poolAvl, vaultAvl))
        val status = synchronizer.syncOnce()
        runtime.chainHeight = status.height
        runtime.nodeHeight = status.nodeHeight
        startOperators()
        val funding = NodeServiceFundingProvider(deployment.node, RosenNodeChainGateway(deployment.node), deployment.fundingAddress)
        val executor = AppkitServiceTransactionExecutor(store, contracts, "mainnet", fundingTree, deployment.node, ownerSecret, indexer)
        val evidenceWatches = PostgresEvidenceWatchStore(jdbcUrl, dbProperties("service_evidence")).also { resources += it }
        val evidence = EvidenceCoordinator(
            listOf(moneroConnector("service", PaymentOperatorPlaceholder.signer, evidenceWatches), ethereumConnector("service", PaymentOperatorPlaceholder.signer, evidenceWatches)),
            evidenceWatches, manifest.disputeMinNanoErg,
        )
        planner = ServiceActionPlanner(store, indexer, poolAvl, vaultAvl, funding, executor, evidence)
        nostr = ServiceNostrWorker(
            relays.map { KtorRelayTransport(it.url, ownerSecret).also { resource -> resources += resource } },
            NostrGateway(relays.map { KtorRelayTransport(it.url, ownerSecret) }, traceSink = traceSink, actor = "live-service") { _, event -> nostr.onEvent(event) },
            ownerSecret, ownerSecret, store, indexer, runtime,
            onPreDealReady = { planner.commitReady(it) },
            onPaymentReady = { dealId, kind, digest, height -> planner.paymentReady(dealId, kind, digest, height) },
        )
        orchestrator = DefaultServiceOrchestrator(store, indexer, nostr, evidence, planner)
        val addressProvider = DefaultAddressProvider(
            mapOf(1 to "monero", 6 to "ethereum"), Network.TESTNET, moneroWallet,
            configuredDeposits = mapOf(6 to serviceSepoliaAddress),
        )
        val quotePolicy = StaticQuotePolicy(listOf(QuotePairPolicy(
            1, "01".repeat(32), 6, USDT_ASSET_ID, 400, 1, 100_000, 250_000_000_000, 250_000_000_000,
        )))
        application = RosenServiceApplication(
            manifest, "mainnet", listOf(descriptor.vault.vaultNftId), descriptor.pools[0].poolNftId, descriptor.pools[1].poolNftId,
            ownerSecret, ownerSecret, relays.map { it.url }, store, indexer, quotePolicy, addressProvider, orchestrator, runtime,
        )
        handler = ServiceRequestHandler(application, store, ownerSecret)
        val metrics = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)
        val mcp = ServiceMcpServer(application, handler, READ_TOKEN, WRITE_TOKEN, metrics)
        server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            serviceHttpApi(application, handler, runtime, READ_TOKEN, WRITE_TOKEN, metrics)
            serviceMcpApi(mcp)
        }.start(wait = false)
        apiUrl = "http://127.0.0.1:${server!!.engine.resolvedConnectors().first().port}"
        nostr.start(scope)
        nostr.publishVaultCatalog(descriptor.vault.vaultNftId, listOf(1, 6), listOf("01".repeat(32), USDT_ASSET_ID))
        repeat(100) {
            if (store.operatorCatalogCount(System.currentTimeMillis() / 1000) >= 16) return
            delay(100)
        }
        error("operator catalogs did not propagate")
    }

    suspend fun work() {
        val status = synchronizer.syncOnce()
        runtime.chainHeight = status.height
        runtime.nodeHeight = status.nodeHeight
        runtime.connectorHealth = orchestrator.evidenceHealth()
        orchestrator.refreshEvidence()
        planner.work()
        planner.recover()
    }

    suspend fun waitForRelaySubscriptions() {
        repeat(100) {
            if (relays.all { it.requests >= 16 }) return
            delay(100)
        }
    }

    private suspend fun startOperators() {
        listOf(deployment.moneroDirectory to 0, deployment.sepoliaDirectory to 1).forEach { (directory, poolIndex) ->
            val poolId = descriptor.pools[poolIndex].poolNftId
            val basis = BasisDriver(directory, deployment.node, RosenNodeChainGateway(deployment.node), deployment.manifest(directory), deployment.contracts(directory), deployment.fundingAddress, deployment.operatorAddresses)
            repeat(8) { index ->
                val schema = "${directory.name}_$index"
                createSchema(schema)
                val secret = basis.secret(deployment.operatorAddresses[index])
                val nostrSecret = secret
                val safety = PostgresSafetyStore(jdbcUrl, dbProperties(schema)).also { resources += it }
                val attestation = if (poolIndex == 0) AttestationOperator(indexer, safety, poolId.hexToBytes(), index, secret, traceSink) else null
                val signer = PaymentOperator(indexer, safety, poolId.hexToBytes(), index, secret, traceSink)
                val watchStore = PostgresEvidenceWatchStore(jdbcUrl, dbProperties(schema)).also { resources += it }
                val connectors = if (poolIndex == 0) listOf(moneroConnector(schema, signer)) else listOf(ethereumConnector(schema, signer))
                val evidence = EvidenceCoordinator(connectors, watchStore, manifest.disputeMinNanoErg)
                val operatorStore = PostgresOperatorStore(jdbcUrl, dbProperties(schema)).also { resources += it }
                val operatorRuntime = OperatorRuntimeState(
                    descriptor.deploymentId, poolId, index,
                    if (poolIndex == 0) setOf(OperatorRole.ATTESTATION, OperatorRole.SOURCE) else setOf(OperatorRole.DESTINATION),
                    false, relaysRequired = relays.size,
                )
                val transports = relays.map { KtorRelayTransport(it.url, nostrSecret).also { resource -> resources += resource } }
                lateinit var worker: OperatorNostrWorker
                val gateway = NostrGateway(transports, traceSink = traceSink, actor = "${directory.name}-$index") { _, event -> worker.onEvent(event) }
                val messenger = PrivateNostrMessenger(gateway, nostrSecret)
                worker = OperatorNostrWorker(transports, gateway, messenger, nostrSecret, operatorStore, operatorRuntime, indexer, attestation, evidence)
                worker.start(scope)
                val expiry = System.currentTimeMillis() / 1000 + 86_400
                val catalog = RosenCatalog(
                    descriptor.deploymentId, poolId, Bip340.publicKey(nostrSecret).toHex(),
                    IdentityCertificates.issueNostr(secret, manifest.deploymentId, Bip340.publicKey(nostrSecret), expiry).toHex(),
                    expiry.toString(), listOf("wss://relay-one", "wss://relay-two"), operatorIndex = index,
                    supportedChains = listOf(if (poolIndex == 0) 1 else 6), supportedAssets = listOf(if (poolIndex == 0) "01".repeat(32) else USDT_ASSET_ID),
                )
                gateway.publish(NostrEvent.sign(nostrSecret, System.currentTimeMillis() / 1000, RosenEventKinds.OPERATOR_CATALOG, listOf(listOf("d", poolId)), Json.encodeToString(RosenCatalog.serializer(), catalog)))
            }
        }
    }

    private fun moneroConnector(schema: String, signer: RosenPaymentSigner, store: PostgresEvidenceWatchStore? = null) = MoneroEvidenceConnector(
        1, indexer, store ?: PostgresEvidenceWatchStore(jdbcUrl, dbProperties(schema)).also { resources += it },
        moneroDaemon, moneroWallet, signer, Network.TESTNET, 2, Slf4jEventLog("live-monero"),
    )

    private fun ethereumConnector(schema: String, signer: RosenPaymentSigner, store: PostgresEvidenceWatchStore? = null) = EthereumEvidenceConnector(
        6, "sepolia", indexer, store ?: PostgresEvidenceWatchStore(jdbcUrl, dbProperties(schema)).also { resources += it }, signer, 2, sepoliaRpc,
        tokenContracts = mapOf(USDT_ASSET_ID to USDT_CONTRACT.removePrefix("0x")),
    )

    private fun createSchema(name: String) {
        DriverManager.getConnection(jdbcUrl, dbProperties()).use { connection ->
            connection.createStatement().use { it.execute("CREATE SCHEMA IF NOT EXISTS $name") }
        }
    }

    private fun dbProperties(schema: String? = null) = Properties().apply {
        setProperty("user", "postgres")
        setProperty("password", "postgres")
        schema?.let { setProperty("currentSchema", it) }
    }

    override fun close() {
        scope.cancel()
        server?.stop(500, 500)
        httpClient.close()
        resources.asReversed().forEach { runCatching { it.close() } }
    }

    companion object {
        const val READ_TOKEN = "live-read-token-32-characters-long"
        const val WRITE_TOKEN = "live-write-token-32-characters-long"
        const val USDT_CONTRACT = "0x7169d38820dfd117c3fa1f22a697dba58d90ba06"
        const val USDT_ASSET_ID = "0000000000000000000000007169d38820dfd117c3fa1f22a697dba58d90ba06"
    }
}

private object PaymentOperatorPlaceholder {
    val signer = RosenPaymentSigner { OperatorResult.Rejected("read_only_collector") }
}
