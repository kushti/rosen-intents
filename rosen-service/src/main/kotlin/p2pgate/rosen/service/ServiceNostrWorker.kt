package p2pgate.rosen.service

import java.math.BigInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import p2pgate.rosen.offchain.IdentityCertificates
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.PaymentProofChunks
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.RosenDealTerms
import p2pgate.rosen.offchain.RosenEventKinds
import p2pgate.rosen.offchain.RosenIndexer
import p2pgate.rosen.offchain.RosenProtocol
import p2pgate.rosen.offchain.RosenSchnorr
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.nostr.NostrEvent
import p2pgate.rosen.offchain.nostr.NostrGateway
import p2pgate.rosen.offchain.nostr.PaymentStamp
import p2pgate.rosen.offchain.nostr.PreDealStamp
import p2pgate.rosen.offchain.nostr.PrivateNostrMessenger
import p2pgate.rosen.offchain.nostr.RelayTransport
import p2pgate.rosen.offchain.nostr.RosenCatalog
import p2pgate.rosen.offchain.sign
import p2pgate.rosen.offchain.toHex

class ServiceNostrWorker(
    private val relays: List<RelayTransport>,
    private val gateway: NostrGateway,
    private val nostrSecret: BigInteger,
    private val ownerSecret: BigInteger,
    private val store: ServiceStore,
    private val indexer: RosenIndexer,
    private val runtime: ServiceRuntimeState,
    private val onPreDealReady: suspend (String) -> Unit,
    private val onPaymentReady: suspend (String, Int, String, Long) -> Unit,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val jobs = mutableListOf<Job>()

    fun start(scope: CoroutineScope) {
        relays.forEach { relay ->
            jobs += scope.launch {
                relay.subscribe(setOf(RosenEventKinds.PRE_DEAL_STAMP, RosenEventKinds.PAYMENT_STAMP, RosenEventKinds.OPERATOR_CATALOG))
                    .collect { event -> gateway.acceptOrSkip(relay.url, event) }
            }
        }
        runtime.relaysUp = jobs.count { it.isActive }
    }

    suspend fun onEvent(event: NostrEvent) {
        if (store.nostrOutcome(event.id) != null) return
        val outcome = runCatching {
            when (event.kind) {
                RosenEventKinds.OPERATOR_CATALOG -> acceptCatalog(event)
                RosenEventKinds.PRE_DEAL_STAMP -> acceptPreDeal(event)
                RosenEventKinds.PAYMENT_STAMP -> acceptPayment(event)
                else -> "ignored"
            }
        }.getOrElse { "invalid:${it.message?.take(100)}" }
        store.recordNostrOutcome(event.id, outcome)
    }

    suspend fun publishVaultCatalog(vaultId: String, supportedChains: List<Int>, supportedAssets: List<String>) {
        val now = clockSeconds()
        val expiry = now + 86_400
        val catalog = RosenCatalog(
            indexer.manifest.deploymentId.toHex(), vaultId, p2pgate.rosen.offchain.nostr.Bip340.publicKey(nostrSecret).toHex(),
            IdentityCertificates.issueNostr(ownerSecret, indexer.manifest.deploymentId, p2pgate.rosen.offchain.nostr.Bip340.publicKey(nostrSecret), expiry).toHex(),
            expiry.toString(), relays.map { it.url }, supportedChains = supportedChains, supportedAssets = supportedAssets,
        )
        val event = NostrEvent.sign(nostrSecret, now, RosenEventKinds.VAULT_CATALOG, listOf(listOf("d", vaultId)), json.encodeToString(RosenCatalog.serializer(), catalog))
        gateway.publish(event)
    }

    suspend fun fanOutPreDeal(record: DealRecord): Int {
        val terms = terms(record)
        val poolId = indexer.vaults[terms.vaultId.toHex()]?.box?.bytes(9)?.toHex() ?: error("untracked vault")
        val catalogs = catalogs(poolId)
        val messenger = PrivateNostrMessenger(gateway, BigInteger(record.perDealNostrSecret, 16))
        catalogs.forEach { catalog ->
            val requestId = digestId(record.dealId, "preDeal:${catalog.operatorIndex}")
            val envelope = envelope(record, requestId, MessageTypes.PRE_DEAL_STAMP_REQUEST, JsonObject(mapOf(
                "dealId" to JsonPrimitive(record.dealId),
                "encodedTerms" to JsonPrimitive(record.encodedTerms),
                "serviceSignature" to JsonPrimitive(record.serviceSignature),
                "expiresAt" to JsonPrimitive(record.expiresAt.toString()),
            ))).sign(ownerSecret)
            val wrap = messenger.send(envelope, 24104, catalog.nostrPubkey.hexToBytes(), clockSeconds())
            store.recordNostrOutcome(wrap.id, "sent:preDeal:${catalog.operatorIndex}")
        }
        return catalogs.size
    }

    suspend fun fanOutPayment(record: DealRecord, request: PaymentProofBody, reportHeight: Long, currentHeight: Long): Int {
        val terms = terms(record)
        val poolId = (if (request.reportKind == 0) terms.sourcePoolId else terms.destinationPoolId).toHex()
        val catalogs = catalogs(poolId)
        val messenger = PrivateNostrMessenger(gateway, BigInteger(record.perDealNostrSecret, 16))
        val proofChunks = PaymentProofChunks.split(request.proof)
        catalogs.forEach { catalog ->
            proofChunks.forEach { chunk ->
                val chunkSuffix = if (chunk.count == 1) "" else ":proofChunk:${chunk.index}"
                val requestId = digestId(record.dealId, "payment:${request.reportKind}:${request.transactionId}:${request.eventIndex}:$reportHeight:${catalog.operatorIndex}$chunkSuffix")
                val body = JsonObject(buildMap {
                    put("dealId", JsonPrimitive(record.dealId))
                    put("encodedTerms", JsonPrimitive(record.encodedTerms))
                    put("reportKind", JsonPrimitive(request.reportKind))
                    put("address", JsonPrimitive(request.address))
                    put("txid", JsonPrimitive(request.transactionId))
                    put("eventIndex", JsonPrimitive(request.eventIndex))
                    put("proof", JsonPrimitive(chunk.text))
                    put("reportHeight", JsonPrimitive(reportHeight))
                    put("currentHeight", JsonPrimitive(currentHeight))
                    put("expiresAt", JsonPrimitive(record.expiresAt.toString()))
                    if (chunk.count > 1) {
                        put("proofChunkIndex", JsonPrimitive(chunk.index))
                        put("proofChunkCount", JsonPrimitive(chunk.count))
                        put("proofDigest", JsonPrimitive(chunk.digest))
                    }
                })
                val envelope = envelope(record, requestId, MessageTypes.PAYMENT_STAMP_REQUEST, body).sign(ownerSecret)
                val wrap = messenger.send(envelope, 24107, catalog.nostrPubkey.hexToBytes(), clockSeconds())
                store.recordNostrOutcome(wrap.id, "sent:payment:${request.reportKind}:${catalog.operatorIndex}")
            }
        }
        return catalogs.size
    }

    private fun acceptCatalog(event: NostrEvent): String {
        require(event.verify())
        val catalog = json.decodeFromString(RosenCatalog.serializer(), event.content)
        val poolId = catalog.objectId
        val index = catalog.operatorIndex ?: error("operator index is required")
        val pool = indexer.pools[poolId]?.takeIf { it.formed } ?: error("untracked pool")
        require(index in 0..7 && catalog.deploymentId == indexer.manifest.deploymentId.toHex())
        require(catalog.expiresAt.toLong() > clockSeconds() && catalog.nostrPubkey == event.pubkey)
        require(event.tags.firstOrNull { it.firstOrNull() == "d" }?.getOrNull(1) == poolId)
        require(catalog.relays.distinct().size >= 2 && catalog.relays.all { it.startsWith("wss://") })
        val message = IdentityCertificates.nostrMessage(indexer.manifest.deploymentId, catalog.nostrPubkey.hexToBytes(), catalog.expiresAt.toLong())
        require(RosenSchnorr.verify(pool.box.byteLists(4)[index], message, catalog.certificate.hexToBytes()))
        store.upsertOperatorCatalog(OperatorCatalogRecord(poolId, index, catalog))
        return "catalog:$poolId:$index"
    }

    private suspend fun acceptPreDeal(event: NostrEvent): String {
        require(event.verify())
        val stamp = json.decodeFromString(PreDealStamp.serializer(), event.content)
        val record = store.deal(stamp.dealId) ?: return "unknown_deal"
        val terms = terms(record)
        val pool = indexer.pools[stamp.poolId] ?: return "untracked_pool"
        require(stamp.deploymentId == indexer.manifest.deploymentId.toHex() && stamp.vaultId == terms.vaultId.toHex())
        require(stamp.nonce == terms.nonce.toString() && stamp.operatorIndex in 0..7)
        val message = RosenProtocol.preDealMessage(stamp.poolId.hexToBytes(), terms.dealId)
        require(RosenSchnorr.verify(pool.box.byteLists(4)[stamp.operatorIndex], message, stamp.signature.hexToBytes()))
        val added = store.recordPreDealStamp(PreDealStampRecord(event.id, stamp))
        if (added) onPreDealReady(stamp.dealId)
        return "preDeal:${stamp.operatorIndex}"
    }

    private suspend fun acceptPayment(event: NostrEvent): String {
        require(event.verify())
        val stamp = json.decodeFromString(PaymentStamp.serializer(), event.content)
        if (store.deal(stamp.dealId) == null) return "unknown_deal"
        val pool = indexer.pools[stamp.poolId] ?: return "untracked_pool"
        require(stamp.deploymentId == indexer.manifest.deploymentId.toHex() && stamp.operatorIndex in 0..7)
        val message = RosenProtocol.paymentMessage(
            stamp.poolId.hexToBytes(), stamp.dealId.hexToBytes(), stamp.reportKind, stamp.eventDigest.hexToBytes(), stamp.reportHeight.toLong(),
        )
        require(RosenSchnorr.verify(pool.box.byteLists(4)[stamp.operatorIndex], message, stamp.signature.hexToBytes()))
        val added = store.recordPaymentStamp(PaymentStampRecord(event.id, stamp))
        if (added) onPaymentReady(stamp.dealId, stamp.reportKind, stamp.eventDigest, stamp.reportHeight.toLong())
        return "payment:${stamp.reportKind}:${stamp.operatorIndex}"
    }

    private fun catalogs(poolId: String): List<RosenCatalog> {
        val catalogs = (0 until 8).map { store.operatorCatalog(poolId, it, clockSeconds())?.catalog ?: error("missing operator catalog $poolId:$it") }
        require(catalogs.map { it.nostrPubkey }.distinct().size == 8) { "duplicate operator Nostr keys" }
        return catalogs
    }

    private fun envelope(record: DealRecord, requestId: String, type: String, body: JsonObject) = ProtocolEnvelope.create(
        indexer.manifest.deploymentId.toHex(), record.traceId, requestId, type, body, "rosen-service", clockSeconds(), record.expiresAt,
    )

    private fun terms(record: DealRecord) = RosenDealTerms.decode(record.encodedTerms.hexToBytes(), indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount)
    private fun digestId(dealId: String, suffix: String) = p2pgate.dealprotocol.Blake2b256.digest(dealId.hexToBytes(), suffix.encodeToByteArray()).toHex()

    private companion object { val json = Json }
}
