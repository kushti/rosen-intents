package p2pgate.rosen.offchain

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import java.math.BigInteger
import java.sql.DriverManager
import java.util.Collections
import java.util.Properties
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import p2pgate.dealprotocol.Blake2b256
import p2pgate.monero.MoneroAddress
import p2pgate.monero.verifier.DaemonBlockHeader
import p2pgate.monero.verifier.DaemonTx
import p2pgate.monero.verifier.PostgresRosenWatchStore
import p2pgate.monero.verifier.RosenMoneroPipeline
import p2pgate.rosen.offchain.nostr.KtorRelayTransport
import p2pgate.rosen.offchain.nostr.Bip340
import p2pgate.rosen.offchain.nostr.LocalNostrRelay
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger
import p2pgate.rosen.offchain.nostr.QuorumStamp
import p2pgate.rosen.offchain.nostr.StampEvents
import p2pgate.rosen.trace.InMemoryTraceStore

internal data class PaymentEvidence(
    val stamps: List<PaymentStamp>,
    val eventIds: List<String>,
    val quorum: QuorumStamp,
)

internal data class PaymentRun(
    val reportKind: Int,
    val reportHeight: Long,
    val stamps: List<PaymentStamp>,
    val eventIds: List<String>,
    val pipelines: List<RosenMoneroPipeline>,
)

internal class RosenEndToEndHarness : AutoCloseable {
    val env = RosenFactoryContractSpec().FactoryEnvironment()
    val traceStore = InMemoryTraceStore()
    val traceSink = TraceSink { traceStore.record(it) }
    val daemon = FakeDaemonRpc().apply { headers[1990] = DaemonBlockHeader(1990, "ef".repeat(32)) }
    val wallet = FakeWalletRpc()
    val terms: RosenDealTerms
    val traceId: String
    val relays = listOf(LocalNostrRelay(), LocalNostrRelay())

    private val postgres = EmbeddedPostgres.builder().start()
    private val jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
    private val scope = CoroutineScope(Dispatchers.IO)
    private val resources = mutableListOf<AutoCloseable>()
    private val publicEvents = Collections.synchronizedList(mutableListOf<NostrEvent>())
    private val nostrSecrets = List(8) { BigInteger.valueOf(1001L + it) }
    private val vaultNostrSecret = BigInteger.valueOf(2000L)
    private val safetyStores = mutableListOf<PostgresSafetyStore>()
    private val attestationOperators: List<AttestationOperator>
    private val httpClient = HttpClient(CIO) { install(ContentNegotiation) { json() } }
    private var httpServer: EmbeddedServer<*, *>? = null
    private var httpUrl: String? = null
    private lateinit var vaultGateway: NostrGateway
    private lateinit var vaultMessenger: PrivateNostrMessenger
    private var started = false

    init {
        val address = MoneroAddress.decodeAddress(TEST_MONERO_ADDRESS)
        val vault = env.vaultIdBytes()
        val amount = 1_000_000_000_000L
        terms = RosenDealTerms(
            vault, 1, 1, ByteArray(32) { 21 }, ByteArray(32) { 1 },
            RosenMonero.addressCommitment(address, RosenMonero.AddressField.SERVICE_DEPOSIT, vault, 1, amount),
            env.backupRecipientHash(), amount, 2, ByteArray(32) { 22 },
            RosenMonero.addressCommitment(address, RosenMonero.AddressField.RECEIVING, vault, 1, amount),
            amount, 100, env.sourcePoolIdBytes(), env.destinationPoolIdBytes(), 100_000, 2_000_000,
        )
        traceId = Blake2b256.digest(terms.dealId).toHex()
        attestationOperators = (0 until 8).map { index ->
            val store = PostgresSafetyStore(jdbcUrl).also { safetyStores += it }
            AttestationOperator(env.indexer, store, env.attestationPoolIdBytes(), index, env.operatorBigInteger(index), traceSink)
        }
    }

    suspend fun start() {
        check(!started)
        started = true
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use {
                it.executeUpdate("CREATE SCHEMA source_pool")
                it.executeUpdate("CREATE SCHEMA destination_pool")
            }
        }
        startHttp()
        val transports = relays.map { KtorRelayTransport(it.url, authSecret = BigInteger.ONE).also(resources::add) }
        val operatorMessengers = mutableListOf<PrivateNostrMessenger>()
        lateinit var gateway: NostrGateway
        gateway = NostrGateway(transports, traceSink = traceSink, actor = "rosen-workers") { _, event ->
            if (event.kind == RosenEventKinds.GIFT_WRAP || event.kind == RosenEventKinds.EPHEMERAL_GIFT_WRAP) {
                val delivery = operatorMessengers.indices.firstNotNullOfOrNull { index ->
                    runCatching { operatorMessengers[index].receive(event, nostrSecrets[index]) }.getOrNull()?.let { index to it }
                }
                if (delivery != null) {
                    val (index, envelope) = delivery
                    if (envelope.verifySignature(RosenSchnorr.publicKey(env.ownerBigInteger()))) {
                        val request = PreDealRequest(
                            envelope.body.getValue("encodedTerms").jsonPrimitive.content.hexToBytes(),
                            envelope.body.getValue("serviceSignature").jsonPrimitive.content.hexToBytes(),
                            envelope.body.getValue("expiresAt").jsonPrimitive.content.toLong(),
                        )
                        val result = attestationOperators[index].attest(request, NOW)
                        if (result is OperatorResult.Accepted) {
                            gateway.publish(StampEvents.preDeal(nostrSecrets[index], NOW, result.value, traceId))
                        }
                    }
                }
            } else {
                publicEvents += event
            }
        }
        vaultGateway = gateway
        vaultMessenger = PrivateNostrMessenger(gateway, vaultNostrSecret)
        (0 until 8).forEach { index -> operatorMessengers += PrivateNostrMessenger(gateway, nostrSecrets[index]) }
        val kinds = setOf(
            RosenEventKinds.PRE_DEAL_STAMP, RosenEventKinds.PAYMENT_STAMP,
            RosenEventKinds.GIFT_WRAP, RosenEventKinds.EPHEMERAL_GIFT_WRAP,
        )
        transports.forEach { transport ->
            scope.launch {
                transport.subscribe(kinds).collect { gateway.accept(transport.url, it) }
            }
        }
        try {
            waitFor { relays.all { it.requests >= 1 } }
        } catch (error: kotlinx.coroutines.TimeoutCancellationException) {
            error("relay subscriptions did not start: ${relays.map { it.requests }}")
        }
    }

    suspend fun commit(height: Int = 1000): ChainTransaction {
        val serviceSignature = signTerms()
        (0 until 8).forEach { index ->
            val requestId = Blake2b256.digest(terms.dealId, "preDeal:$index".encodeToByteArray()).toHex()
            val envelope = ProtocolEnvelope.create(
                env.indexer.manifest.deploymentId.toHex(), traceId, requestId, MessageTypes.PRE_DEAL_STAMP_REQUEST,
                JsonObject(mapOf(
                    "dealId" to JsonPrimitive(terms.dealId.toHex()),
                    "encodedTerms" to JsonPrimitive(terms.encode().toHex()),
                    "serviceSignature" to JsonPrimitive(serviceSignature.toHex()),
                    "expiresAt" to JsonPrimitive(EXPIRY.toString()),
                )), "vault-service", NOW, EXPIRY,
            ).sign(env.ownerBigInteger())
            vaultMessenger.send(envelope, MessageTypes.PRE_DEAL_STAMP_REQUEST.hashCode() and 0xffff, Bip340.publicKey(nostrSecrets[index]), NOW)
        }
        waitFor { eventSnapshot().count { it.kind == RosenEventKinds.PRE_DEAL_STAMP } >= 8 }
        val quorum = StampEvents.collectPreDeal(
            eventSnapshot(), env.indexer.manifest.deploymentId, env.attestationPoolIdBytes(), env.vaultIdBytes(), terms.nonce,
            terms.dealId, (0 until 8).map(env::operatorBigInteger).map(RosenSchnorr::publicKey), NOW,
        ) ?: error("pre-deal quorum was not collected")
        val (tree, proof) = env.commitTreeUpdate(terms)
        val transaction = env.withRealBoxIds(RosenTransactionFactory.commit(
            env.indexer, terms, serviceSignature, quorum, tree, proof, "commit", height, traceSink,
        ))
        check(env.verifyCommit(transaction)) { "Commit failed the real vault contract" }
        check(env.indexer.apply(transaction)) { "Commit was rejected by the indexer" }
        safetyStores.forEach { it.confirmNonce(env.vaultIdBytes(), terms.nonce, terms.dealId) }
        return transaction
    }

    suspend fun payment(reportKind: Int, txid: String, reportHeight: Long = 1000, currentHeight: Long = 1000): PaymentEvidence {
        val run = publishPayment(reportKind, txid, reportHeight, currentHeight)
        val quorum = collectPayment(run) ?: error("payment quorum was not collected")
        return PaymentEvidence(run.stamps, run.eventIds, quorum)
    }

    suspend fun publishPayment(reportKind: Int, txid: String, reportHeight: Long = 1000, currentHeight: Long = 1000): PaymentRun {
        daemon.txs[txid] = DaemonTx(txid, 1990, false, 0uL, listOf(txid))
        val pool = if (reportKind == 0) env.sourcePoolIdBytes() else env.destinationPoolIdBytes()
        val stamps = mutableListOf<PaymentStamp>()
        val eventIds = mutableListOf<String>()
        val pipelines = mutableListOf<RosenMoneroPipeline>()
        (0 until 5).forEach { index ->
            val safety = PostgresSafetyStore(jdbcUrl).also(resources::add)
            val signer = PaymentOperator(env.indexer, safety, pool, index, env.operatorBigInteger(index), traceSink)
            val watchProperties = Properties().apply { setProperty("currentSchema", if (reportKind == 0) "source_pool" else "destination_pool") }
            val watch = PostgresRosenWatchStore(jdbcUrl, watchProperties).also(resources::add)
            val pipeline = RosenMoneroPipeline(
                env.indexer, watch, daemon, wallet, signer, p2pgate.monero.Network.MAINNET, 10, RecordingEventLog(), AllOutputsPaid,
            )
            pipelines += pipeline
            val registration = pipeline.register(terms.encode(), TEST_MONERO_ADDRESS, reportKind, EXPIRY, null, NOW)
            check(registration is RosenMoneroPipeline.RegisterResult.Registered) { "watch registration failed: $registration" }
            val outcome = pipeline.attest(terms.dealId.toHex(), txid, "proof-for-tests", reportHeight, currentHeight, NOW)
            val accepted = outcome as? RosenMoneroPipeline.AttestOutcome.Accepted ?: error("payment was not accepted: $outcome")
            stamps += accepted.stamp
            val event = StampEvents.payment(nostrSecrets[index], NOW, accepted.stamp, traceId)
            check(vaultGateway.publish(event).values.all { it.isSuccess })
            eventIds += event.id
        }
        waitFor {
            eventSnapshot().mapNotNull(::paymentStamp).count {
                it.reportKind == reportKind && it.dealId == terms.dealId.toHex() && it.eventDigest == stamps.first().eventDigest
            } >= 5
        }
        return PaymentRun(reportKind, reportHeight, stamps, eventIds, pipelines)
    }

    suspend fun collectPayment(run: PaymentRun, dependsOn: PaymentRun? = null): QuorumStamp? {
        if (dependsOn != null && collectPayment(dependsOn) == null) return null
        val current = run.stamps.map { stamp -> run.pipelines[stamp.operatorIndex].isCurrent(stamp) }
        val pool = if (run.reportKind == 0) env.sourcePoolIdBytes() else env.destinationPoolIdBytes()
        return StampEvents.collectPayment(
            eventSnapshot(), env.indexer.manifest.deploymentId, pool, terms.dealId, run.reportKind,
            run.stamps.first().eventDigest.hexToBytes(), run.reportHeight,
            (0 until 8).map(env::operatorBigInteger).map(RosenSchnorr::publicKey),
        ) { stamp -> current.getOrElse(stamp.operatorIndex) { false } }
    }

    fun currentDeal(): RosenBox = env.indexer.deals.values.single { it.box.bytes(4).contentEquals(terms.dealId) }.box

    private suspend fun signTerms(): ByteArray {
        val requestId = Blake2b256.digest(terms.dealId, "serviceSign".encodeToByteArray()).toHex()
        val request = ProtocolEnvelope.create(
            env.indexer.manifest.deploymentId.toHex(), traceId, requestId, MessageTypes.DEAL_PROPOSAL,
            JsonObject(mapOf("dealId" to JsonPrimitive(terms.dealId.toHex()), "encodedTerms" to JsonPrimitive(terms.encode().toHex()))),
            "integration-client", NOW, EXPIRY,
        )
        val response = httpClient.post("${checkNotNull(httpUrl)}/v1/vault/deals/sign") {
            header("Authorization", "Bearer integration-test")
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body<ProtocolEnvelope>()
        response.validate(NOW)
        return response.body.getValue("serviceSignature").jsonPrimitive.content.hexToBytes()
    }

    private fun startHttp() {
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            edgeApi("vault", "integration-test", traceSink = traceSink, handler = { _, incoming ->
                val encoded = incoming.body.getValue("encodedTerms").jsonPrimitive.content.hexToBytes()
                val signature = RosenSchnorr.sign(env.ownerBigInteger(), RosenProtocol.serviceMessage(encoded))
                ProtocolEnvelope.create(
                    env.indexer.manifest.deploymentId.toHex(), traceId,
                    Blake2b256.digest(incoming.requestId.hexToBytes(), "response".encodeToByteArray()).toHex(),
                    MessageTypes.SERVICE_TERMS_SIGNATURE,
                    JsonObject(mapOf(
                        "dealId" to JsonPrimitive(terms.dealId.toHex()),
                        "encodedTerms" to JsonPrimitive(encoded.toHex()),
                        "serviceSignature" to JsonPrimitive(signature.toHex()),
                        "expiresAt" to JsonPrimitive(EXPIRY.toString()),
                    )), "vault-service", NOW, EXPIRY, parentMessageId = incoming.requestId,
                )
                })
        }.start(wait = false)
        httpServer = server
        httpUrl = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().first().port }}"
    }

    private fun eventSnapshot(): List<NostrEvent> = synchronized(publicEvents) { publicEvents.toList() }

    private fun paymentStamp(event: NostrEvent): PaymentStamp? = if (event.kind != RosenEventKinds.PAYMENT_STAMP) null else {
        runCatching { kotlinx.serialization.json.Json.decodeFromString(PaymentStamp.serializer(), event.content) }.getOrNull()
    }

    private suspend fun waitFor(predicate: () -> Boolean) = withTimeout(20_000) {
        while (!predicate()) delay(25)
    }

    override fun close() {
        scope.cancel()
        httpClient.close()
        httpServer?.stop(1000, 1000)
        resources.asReversed().forEach { runCatching { it.close() } }
        safetyStores.forEach { runCatching { it.close() } }
        relays.forEach { it.close() }
        postgres.close()
    }

    companion object {
        const val NOW = 1_800_000_000L
        const val EXPIRY = 1_900_000_000L
    }
}

internal const val TEST_MONERO_ADDRESS = "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"
