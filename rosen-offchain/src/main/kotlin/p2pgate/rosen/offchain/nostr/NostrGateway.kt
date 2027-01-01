package p2pgate.rosen.offchain.nostr

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import java.util.concurrent.ConcurrentHashMap
import java.math.BigInteger
import p2pgate.dealprotocol.Blake2b256
import p2pgate.rosen.offchain.NoOpTraceSink
import p2pgate.rosen.offchain.TraceMessage
import p2pgate.rosen.offchain.TraceMode
import p2pgate.rosen.offchain.TracePhase
import p2pgate.rosen.offchain.TraceRecord
import p2pgate.rosen.offchain.TraceSink
import p2pgate.rosen.offchain.TraceTransport
import p2pgate.rosen.offchain.hexToBytes
import p2pgate.rosen.offchain.traceObservation
import p2pgate.rosen.offchain.toHex
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Transport abstraction for publishing events and subscribing to Nostr event kinds. */
interface RelayTransport {
    val url: String
    suspend fun publish(event: NostrEvent)
    fun subscribe(kinds: Set<Int>): Flow<NostrEvent>
}

fun interface GatewayWorker {
    suspend fun onEvent(relayUrl: String, event: NostrEvent)
}

/** Publishes verified events across relays and deduplicates, rate-limits, and traces inbound delivery. */
class NostrGateway(
    private val relays: List<RelayTransport>,
    private val maxEventsPerSecond: Int = 100,
    private val traceSink: TraceSink = NoOpTraceSink,
    private val traceMode: TraceMode = TraceMode.METADATA,
    private val actor: String = "nostr-gateway",
    private val worker: GatewayWorker,
) {
    private val seen = ConcurrentHashMap.newKeySet<String>()
    private val arrivals = ConcurrentHashMap<String, LongArray>()

    suspend fun publish(event: NostrEvent): Map<String, Result<Unit>> {
        require(event.verify()) { "refusing to publish an invalid event" }
        require(event.json().encodeToByteArray().size <= NostrEvent.MAX_EVENT_BYTES) { "event is too large" }
        return coroutineScope {
            relays.map { relay ->
                async {
                    val message = messageFor(event, actor, relay.url)
                    traceSink.record(TraceRecord(message, observation(message, TracePhase.SEND, "sent")))
                    val result = runCatching { relay.publish(event) }
                    result.exceptionOrNull()?.let {
                        traceSink.record(TraceRecord(message, observation(message, TracePhase.ERROR, "publish_failed", it.message)))
                    }
                    relay.url to result
                }
            }.awaitAll().toMap()
        }
    }

    suspend fun accept(relayUrl: String, event: NostrEvent) {
        val message = messageFor(event, relayUrl, actor)
        traceSink.record(TraceRecord(message, observation(message, TracePhase.RECEIVE, "received")))
        try {
            require(event.json().encodeToByteArray().size <= NostrEvent.MAX_EVENT_BYTES) { "event is too large" }
            require(event.verify()) { "invalid event signature" }
            traceSink.record(TraceRecord(message, observation(message, TracePhase.VALIDATION, "validated")))
            if (!allow(event.pubkey)) {
                traceSink.record(TraceRecord(message, observation(message, TracePhase.ERROR, "rate_limited")))
                return
            }
            if (!seen.add(event.id)) {
                traceSink.record(TraceRecord(message, observation(message, TracePhase.PROCESSING, "duplicate")))
                return
            }
            traceSink.record(TraceRecord(message, observation(message, TracePhase.PROCESSING, "forwarded")))
            worker.onEvent(relayUrl, event)
            traceSink.record(TraceRecord(message, observation(message, TracePhase.COMPLETE, "completed")))
        } catch (error: Throwable) {
            traceSink.record(TraceRecord(message, observation(message, TracePhase.ERROR, "failed", error.message)))
            throw error
        }
    }

    /** For relay subscriptions: a message that fails is recorded and skipped, so that it does not end the subscription. */
    suspend fun acceptOrSkip(relayUrl: String, event: NostrEvent) {
        try {
            accept(relayUrl, event)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // accept has recorded the failure in the trace.
        }
    }

    private fun messageFor(event: NostrEvent, source: String, destination: String): TraceMessage {
        val private = event.kind == 1059 || event.kind == 21059
        return TraceMessage(
            messageId = event.id,
            traceId = event.tag("trace") ?: Blake2b256.digest(event.id.hexToBytes()).toHex(),
            deploymentId = event.tag("deployment") ?: "00".repeat(32),
            dealId = event.tag("d"),
            requestId = event.id,
            messageType = "NostrEvent:${event.kind}",
            sourceActor = source,
            destinationActor = destination,
            transport = TraceTransport.NOSTR,
            endpoint = destination,
            protocolObjectId = event.id,
            payloadHash = Blake2b256.digest(event.content.encodeToByteArray()).toHex(),
            payload = if (traceMode == TraceMode.FULL || !private) event.content else null,
            encrypted = private,
            sentAt = event.createdAt,
            expiresAt = event.tag("expiration")?.toLongOrNull(),
        )
    }

    private fun observation(message: TraceMessage, phase: TracePhase, status: String, error: String? = null) =
        traceObservation(message, phase, actor, status, System.currentTimeMillis() / 1000, error)

    private fun allow(pubkey: String): Boolean {
        val now = System.nanoTime()
        val window = arrivals.compute(pubkey) { _, previous ->
            val current = previous ?: LongArray(2)
            if (now - current[0] >= 1_000_000_000L) {
                current[0] = now
                current[1] = 0
            }
            current[1]++
            current
        }!!
        return window[1] <= maxEventsPerSecond
    }
}

/** WebSocket relay transport with publish acknowledgement, authentication, and reconnecting subscriptions. */
class KtorRelayTransport(
    override val url: String,
    private val authSecret: BigInteger? = null,
    private val client: HttpClient = HttpClient(CIO) { install(WebSockets) },
) : RelayTransport, AutoCloseable {
    override suspend fun publish(event: NostrEvent) {
        withTimeout(10_000) {
            client.webSocket(url) {
                send(Frame.Text(JsonArrayEncoder.event(event)))
                for (frame in incoming) {
                    if (frame !is Frame.Text) continue
                    val message = Json.parseToJsonElement(frame.readText()).jsonArray
                    if (message.firstOrNull()?.jsonPrimitive?.content == "AUTH" && authSecret != null) {
                        send(Frame.Text(JsonArrayEncoder.auth(Nip42.authEvent(authSecret, url, message[1].jsonPrimitive.content, System.currentTimeMillis() / 1000))))
                        continue
                    }
                    if (message.firstOrNull()?.jsonPrimitive?.content == "OK" &&
                        message.getOrNull(1)?.jsonPrimitive?.content == event.id
                    ) {
                        if (message[2].jsonPrimitive.boolean) return@webSocket
                        error(message.getOrNull(3)?.jsonPrimitive?.content ?: "relay rejected event")
                    }
                }
                error("relay closed without acknowledgement")
            }
        }
    }

    override fun subscribe(kinds: Set<Int>): Flow<NostrEvent> = callbackFlow {
        var retryDelay = 100L
        while (currentCoroutineContext().isActive) {
            try {
                client.webSocket(url) {
                    send(Frame.Text(JsonArrayEncoder.request("rosen", kinds)))
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val message = runCatching { Json.parseToJsonElement(frame.readText()).jsonArray }.getOrElse { continue }
                        if (message.firstOrNull()?.jsonPrimitive?.content == "AUTH" && authSecret != null) {
                            send(Frame.Text(JsonArrayEncoder.auth(Nip42.authEvent(authSecret, url, message[1].jsonPrimitive.content, System.currentTimeMillis() / 1000))))
                            continue
                        }
                        if (message.firstOrNull()?.jsonPrimitive?.content == "EVENT" && message.size >= 3) {
                            val event = runCatching { NostrEvent.parse(message[2].jsonObject.toString()) }.getOrElse { continue }
                            if (event.kind in kinds) trySend(event)
                        }
                    }
                }
                retryDelay = 100L
                delay(100)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                delay(retryDelay)
                retryDelay = (retryDelay * 2).coerceAtMost(2_000L)
            }
        }
    }

    override fun close() = client.close()
}

private object JsonArrayEncoder {
    fun event(event: NostrEvent): String = """["EVENT",${event.json()}]"""
    fun auth(event: NostrEvent): String = """["AUTH",${event.json()}]"""
    fun request(subscriptionId: String, kinds: Set<Int>): String {
        val filter = kinds.joinToString(",") { it.toString() }
        return """["REQ","$subscriptionId",{"kinds":[$filter]}]"""
    }
}
