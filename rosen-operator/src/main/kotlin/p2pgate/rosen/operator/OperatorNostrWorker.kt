package p2pgate.rosen.operator

import java.math.BigInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import p2pgate.rosen.offchain.*
import p2pgate.rosen.offchain.nostr.*
import p2pgate.monero.verifier.RosenMoneroPipeline
import p2pgate.rosen.evidence.*

class OperatorNostrWorker(
    private val relays: List<RelayTransport>,
    private val gateway: NostrGateway,
    private val messenger: PrivateNostrMessenger,
    private val nostrSecret: BigInteger,
    private val store: OperatorStore,
    private val runtime: OperatorRuntimeState,
    private val indexer: RosenIndexer,
    private val attestation: AttestationOperator?,
    private val payments: EvidenceCoordinator?,
) {
    private val paymentStamps = mutableMapOf<String, PaymentStamp>()
    private val preDealStamps = mutableMapOf<String, PreDealStamp>()
    private val proofChunks = PaymentProofChunkAssembler()
    private val jobs = mutableListOf<Job>()

    fun start(scope: CoroutineScope) {
        relays.forEach { relay ->
            jobs += scope.launch {
                relay.subscribe(setOf(RosenEventKinds.PRE_DEAL_STAMP, RosenEventKinds.PAYMENT_STAMP, RosenEventKinds.GIFT_WRAP, RosenEventKinds.EPHEMERAL_GIFT_WRAP))
                    .collect { event -> gateway.accept(relay.url, event) }
            }
        }
        runtime.relaysUp = jobs.count { it.isActive }
    }

    suspend fun onEvent(event: NostrEvent) {
        if (store.nostrOutcome(event.id) != null) return
        val outcome = when (event.kind) {
            RosenEventKinds.PRE_DEAL_STAMP -> observePreDeal(event)
            RosenEventKinds.PAYMENT_STAMP -> observePayment(event)
            RosenEventKinds.GIFT_WRAP, RosenEventKinds.EPHEMERAL_GIFT_WRAP -> handlePrivate(event)
            else -> "ignored"
        }
        store.recordNostrOutcome(event.id, outcome)
    }

    private fun observePreDeal(event: NostrEvent): String {
        val stamp = json.decodeFromString(PreDealStamp.serializer(), event.content)
        val pool = indexer.pools[stamp.poolId] ?: return "untracked_pool"
        val key = pool.box.byteLists(4).getOrNull(stamp.operatorIndex) ?: return "invalid_operator"
        val valid = stamp.deploymentId == runtime.deploymentId && stamp.poolId == runtime.poolId &&
            RosenSchnorr.verify(key, RosenProtocol.preDealMessage(stamp.poolId.hexToBytes(), stamp.dealId.hexToBytes()), stamp.signature.hexToBytes())
        if (!valid) return "invalid_stamp"
        preDealStamps["${stamp.dealId}:${stamp.operatorIndex}"] = stamp
        runtime.updateQuorum(QuorumResponse(stamp.dealId, null, preDealStamps.count { it.value.dealId == stamp.dealId }, 5, evidenceCurrent = true))
        return "observed"
    }

    private fun observePayment(event: NostrEvent): String {
        val stamp = json.decodeFromString(PaymentStamp.serializer(), event.content)
        val pool = indexer.pools[stamp.poolId] ?: return "untracked_pool"
        val key = pool.box.byteLists(4).getOrNull(stamp.operatorIndex) ?: return "invalid_operator"
        val message = RosenProtocol.paymentMessage(
            stamp.poolId.hexToBytes(), stamp.dealId.hexToBytes(), stamp.reportKind,
            stamp.eventDigest.hexToBytes(), stamp.reportHeight.toLong(),
        )
        if (stamp.deploymentId != runtime.deploymentId || stamp.poolId != runtime.poolId || !RosenSchnorr.verify(key, message, stamp.signature.hexToBytes())) {
            return "invalid_stamp"
        }
        paymentStamps["${stamp.dealId}:${stamp.reportKind}:${stamp.eventDigest}:${stamp.reportHeight}:${stamp.operatorIndex}"] = stamp
        val count = paymentStamps.values.count {
            it.dealId == stamp.dealId && it.reportKind == stamp.reportKind && it.eventDigest == stamp.eventDigest && it.reportHeight == stamp.reportHeight
        }
        runtime.updateQuorum(QuorumResponse(stamp.dealId, stamp.reportKind, count, 5, evidenceCurrent = false))
        return "observed"
    }

    private suspend fun handlePrivate(event: NostrEvent): String {
        if (runtime.readOnly || store.isAutomationPaused()) return "paused"
        val envelope = messenger.receive(event, nostrSecret)
        if (envelope.deploymentId != runtime.deploymentId) return "wrong_deployment"
        return when (envelope.messageType) {
            MessageTypes.PRE_DEAL_STAMP_REQUEST -> handlePreDeal(envelope)
            MessageTypes.PAYMENT_STAMP_REQUEST -> handlePayment(envelope)
            else -> "unsupported_message"
        }
    }

    private suspend fun handlePreDeal(envelope: ProtocolEnvelope): String {
        val operator = attestation ?: return "wrong_role"
        val encoded = envelope.body.required("encodedTerms").hexToBytes()
        val terms = RosenDealTerms.decode(encoded, indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount)
        val vault = indexer.vaults[terms.vaultId.toHex()] ?: return "untracked_vault"
        if (!envelope.verifySignature(vault.box.group(4))) return "invalid_request_signature"
        val request = PreDealRequest(
            encoded, envelope.body.required("serviceSignature").hexToBytes(),
            envelope.body.required("expiresAt").toLong(),
        )
        return when (val result = operator.attest(request, envelope.sentAt.toLong())) {
            is OperatorResult.Accepted -> {
                gateway.publish(StampEvents.preDeal(nostrSecret, envelope.sentAt.toLong(), result.value, envelope.traceId))
                "signed"
            }
            is OperatorResult.Rejected -> "rejected:${result.reason}"
        }
    }

    private suspend fun handlePayment(envelope: ProtocolEnvelope): String {
        val pipeline = payments ?: return "wrong_role"
        val encoded = envelope.body.required("encodedTerms").hexToBytes()
        val terms = RosenDealTerms.decode(encoded, indexer.manifest.disputeMinNanoErg, indexer.manifest.minimumPayoutAmount)
        val vault = indexer.vaults[terms.vaultId.toHex()] ?: return "untracked_vault"
        if (!envelope.verifySignature(vault.box.group(4))) return "invalid_request_signature"
        val reportKind = envelope.body.required("reportKind").toInt()
        val txid = envelope.body.required("txid")
        val eventIndex = envelope.body["eventIndex"]?.jsonPrimitive?.longOrNull ?: 0
        val reportHeight = envelope.body.required("reportHeight").toLong()
        val chunkCount = envelope.body["proofChunkCount"]?.jsonPrimitive?.intOrNull ?: 1
        val chunkIndex = envelope.body["proofChunkIndex"]?.jsonPrimitive?.intOrNull ?: 0
        val chunkDigest = envelope.body["proofDigest"]?.jsonPrimitive?.contentOrNull
        val proof = if (chunkCount == 1) {
            if (chunkIndex != 0 || chunkDigest != null) return "rejected:proof_chunks"
            envelope.body.required("proof")
        } else {
            val key = "${terms.dealId.toHex()}:$reportKind:$txid:$eventIndex:$reportHeight"
            val assembly = try {
                proofChunks.add(
                    key,
                    PaymentProofChunk(envelope.body.required("proof"), chunkIndex, chunkCount, chunkDigest),
                    envelope.expiresAt.toLong(), envelope.sentAt.toLong(),
                )
            } catch (_: IllegalArgumentException) {
                return "rejected:proof_chunks"
            }
            assembly.proof ?: return "pending:proof_chunks:${assembly.received}/${assembly.required}"
        }
        when (val registration = pipeline.register(
            WatchRequest(encoded, envelope.body.required("address"), reportKind, envelope.body.required("expiresAt").toLong(), null, envelope.sentAt.toLong()),
        )) {
            is RegisterResult.Invalid -> return "rejected:${registration.field}"
            RegisterResult.Conflict -> return "registration_conflict"
            is RegisterResult.Registered -> Unit
        }
        return when (
            val outcome = pipeline.attest(
                EvidenceRequest(
                    terms.dealId.toHex(), encoded, reportKind,
                    EventLocator(txid, eventIndex), proof, reportHeight,
                    envelope.body.required("currentHeight").toLong(), envelope.sentAt.toLong(),
                ),
            )
        ) {
            is AttestOutcome.Accepted -> {
                gateway.publish(StampEvents.payment(nostrSecret, envelope.sentAt.toLong(), outcome.stamp, envelope.traceId))
                "signed"
            }
            is AttestOutcome.Pending -> "pending:${outcome.confirmations}/${outcome.required}"
            is AttestOutcome.Rejected -> "rejected:${outcome.reason}"
        }
    }

    private fun JsonObject.required(name: String) = this[name]?.jsonPrimitive?.contentOrNull ?: error("$name is required")

    private companion object {
        val json = Json
    }
}
