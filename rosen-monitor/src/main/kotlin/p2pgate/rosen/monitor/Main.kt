package p2pgate.rosen.monitor

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import p2pgate.rosen.offchain.ChainSynchronizer
import p2pgate.rosen.offchain.RosenErgoNode
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenNodeChainGateway
import p2pgate.rosen.offchain.toHex

fun main() = runBlocking<Unit> {
    val config = MonitorConfig.fromEnv()
    val resources = mutableListOf<AutoCloseable>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val node = RosenErgoNode(config.ergoNodeUrl, config.ergoNodeApiKey).also(resources::add)
        val chain = RosenNodeChainGateway(node)
        val client = HttpClient(CIO)
        resources += AutoCloseable { client.close() }
        val stores = mutableMapOf<String, MonitorStore>()
        val aliases = mutableMapOf<String, Map<String, String>>()
        val syncs = mutableMapOf<String, MonitorChainSync>()
        config.deployments.forEach { loaded ->
            val deployment = loaded.config
            val descriptor = loaded.descriptor
            val manifest = descriptor.deploymentManifest()
            val store = PostgresMonitorStore(config.jdbcUrl, config.jdbcProperties, manifest, deployment.chainStartHeight, deployment.issues.model())
            resources += store
            stores[manifest.deploymentId.toHex()] = store
            aliases[manifest.deploymentId.toHex()] = deployment.serviceAliases
            val synchronizer = ChainSynchronizer(RosenIndexer(manifest), store, chain, deployment.chainStartHeight, config.snapshotIntervalBlocks)
            val sync = MonitorChainSync(store, chain, synchronizer)
            syncs[manifest.deploymentId.toHex()] = sync
            sync.run()
            val runtime = RuntimeCollectors(store, deployment.services.resolve(), deployment.operators.resolve(), client, config.runtimeStaleAfterMs)
            val traces = TraceCollectors(store, deployment.traces.resolve(), client, config.runtimeStaleAfterMs, config.missingTraceGraceSeconds)
            suspend fun pollRuntime() {
                runtime.poll()
                traces.poll()
            }
            if (deployment.services.isNotEmpty() || deployment.operators.isNotEmpty() || deployment.traces.isNotEmpty()) pollRuntime()
            scope.launch {
                while (isActive) {
                    runCatching { sync.run() }.onFailure { System.err.println("monitor sync failed for ${store.deploymentId}: ${it::class.simpleName}") }
                    delay(config.syncPollMs)
                }
            }
            if (deployment.services.isNotEmpty() || deployment.operators.isNotEmpty() || deployment.traces.isNotEmpty()) {
                scope.launch {
                    while (isActive) {
                        runCatching { pollRuntime() }.onFailure { System.err.println("monitor runtime poll failed for ${store.deploymentId}: ${it::class.simpleName}") }
                        delay(config.runtimePollMs)
                    }
                }
            }
        }
        val application = MonitorApplication(stores, aliases, syncs)
        embeddedServer(Netty, host = config.httpHost, port = config.httpPort) {
            monitorApi(application, config.readToken, config.runtimeStaleAfterMs)
        }.start(wait = true)
    } finally {
        scope.cancel()
        resources.asReversed().forEach { resource -> runCatching { resource.close() } }
    }
}

private fun List<MonitorEndpointConfig>.resolve(): List<ResolvedMonitorEndpoint> = map { endpoint ->
    val token = System.getenv(endpoint.readTokenEnv) ?: error("required environment variable ${endpoint.readTokenEnv} is not set")
    ResolvedMonitorEndpoint(endpoint, token)
}
