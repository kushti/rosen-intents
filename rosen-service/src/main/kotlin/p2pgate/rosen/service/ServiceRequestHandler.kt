package p2pgate.rosen.service

import java.math.BigInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.MessageTypes
import p2pgate.rosen.offchain.ProtocolEnvelope
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.sign
import p2pgate.rosen.offchain.toHex

class ServiceRequestConflict(message: String) : IllegalStateException(message)

class ServiceRequestHandler(
    private val application: RosenServiceApplication,
    private val store: ServiceStore,
    private val ownerSecret: BigInteger,
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true }

    suspend fun handle(identity: String, operation: String, incoming: ProtocolEnvelope, expectedDealId: String? = null): ProtocolEnvelope = mutex.withLock {
        val now = clockSeconds()
        incoming.validate(now)
        val deploymentId = application.catalog().deploymentId
        require(incoming.deploymentId == deploymentId) { "wrong_deployment" }
        val expectedType = when (operation) {
            "quotes" -> MessageTypes.QUOTE_REQUEST
            "sign" -> MessageTypes.DEAL_PROPOSAL
            "proofs" -> MessageTypes.PAYMENT_STAMP_REQUEST
            "status" -> "StatusRequest"
            "actions" -> SERVICE_ACTION_REQUEST
            else -> error("unsupported operation")
        }
        require(incoming.messageType == expectedType) { "wrong_message_type" }
        store.request(identity, incoming.sender, incoming.requestId)?.let { existing ->
            if (existing.operation != operation || existing.bodyHash != incoming.bodyHash) {
                throw ServiceRequestConflict("request_id_conflict")
            }
            return@withLock existing.response
        }
        val response = try {
            when (operation) {
                "quotes" -> response(incoming, MessageTypes.QUOTE, application.quote(incoming.sender, incoming.traceId, incoming.body.decode<QuoteRequestBody>()))
                "sign" -> response(incoming, MessageTypes.SERVICE_TERMS_SIGNATURE, application.acceptQuote(incoming.sender, incoming.body.decode<AcceptQuoteBody>()))
                "proofs" -> response(incoming, MessageTypes.WATCH_RESPONSE, application.submitProof(incoming.body.decode<PaymentProofBody>()))
                "status" -> response(incoming, MessageTypes.STATUS, application.dealStatus(incoming.body.decode<StatusRequestBody>().dealId))
                "actions" -> {
                    val request = incoming.body.decode<ServiceActionRequestBody>()
                    require(expectedDealId == null || request.dealId == expectedDealId) { "deal_id_path_mismatch" }
                    response(incoming, SERVICE_ACTION_RESPONSE, application.requestAction(request.dealId, DealActionBody(request.action, request.reportKind, request.paidDigest)).response())
                }
                else -> error("unsupported operation")
            }.sign(ownerSecret)
        } catch (error: Throwable) {
            val result = (error.message ?: "failed").replace(Regex("\\b[0-9a-fA-F]{64}\\b"), "<redacted>")
                .replace(Regex("\\b[1-9A-HJ-NP-Za-km-z]{40,110}\\b"), "<redacted>").take(160)
            store.recordAudit(ServiceAuditRecord(identity, operation, result, false, now))
            throw error
        }
        store.recordRequest(StoredRequest(identity, incoming.sender, incoming.requestId, operation, incoming.bodyHash, response))
        store.recordAudit(ServiceAuditRecord(identity, operation, "ok", true, now))
        response
    }

    private inline fun <reified T> response(incoming: ProtocolEnvelope, type: String, body: T): ProtocolEnvelope {
        val responseId = Blake2b256.digest(incoming.requestId.hexToBytes(), "response".encodeToByteArray()).toHex()
        return ProtocolEnvelope.create(
            incoming.deploymentId, incoming.traceId, responseId, type,
            json.encodeToJsonElement(body).jsonObject, "rosen-service", clockSeconds(), incoming.expiresAt.toLong(), incoming.requestId,
        )
    }

    private inline fun <reified T> JsonObject.decode(): T = json.decodeFromJsonElement(this)

    companion object {
        const val SERVICE_ACTION_REQUEST = "ServiceActionRequest"
        const val SERVICE_ACTION_RESPONSE = "ServiceActionResponse"
    }
}
