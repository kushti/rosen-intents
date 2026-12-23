package p2pgate.rosen.offchain.nostr

import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Minimal in-memory Nostr relay for local integration and reconnect testing. */
class LocalNostrRelay : AutoCloseable {
    private class Session(val sendFrame: suspend (Frame) -> Unit, val closeSession: suspend () -> Unit) {
        val subscriptions = ConcurrentHashMap<String, Set<Int>>()
    }

    private val events = mutableListOf<NostrEvent>()
    private val sessions = CopyOnWriteArraySet<Session>()
    @Volatile private var requestCount = 0
    private val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
        install(WebSockets)
        routing {
            webSocket("/") {
                val session: Session = Session(sendFrame = { frame -> send(frame) }, closeSession = { this@webSocket.cancel() })
                sessions += session
                try {
                    for (frame in incoming) {
                        if (frame !is Frame.Text) continue
                        val message = runCatching { Json.parseToJsonElement(frame.readText()).jsonArray }.getOrElse { continue }
                        when (message.firstOrNull()?.jsonPrimitive?.content) {
                            "EVENT" -> {
                                val event = NostrEvent.parse(message[1].jsonObject.toString())
                                if (!event.verify()) {
                                    send(Frame.Text("""["OK","${event.id}",false,"invalid: bad event"]"""))
                                    continue
                                }
                                events += event
                                sessions.forEach { subscriber ->
                                    subscriber.subscriptions.forEach { (id, kinds) ->
                                        if (kinds.isEmpty() || event.kind in kinds) {
                                            subscriber.sendFrame(Frame.Text("""["EVENT","$id",${event.json()}]"""))
                                        }
                                    }
                                }
                                send(Frame.Text("""["OK","${event.id}",true,""]"""))
                            }
                            "REQ" -> {
                                requestCount++
                                val id = message[1].jsonPrimitive.content
                                val kinds = message.getOrNull(2)?.jsonObject?.get("kinds")?.jsonArray?.map { it.jsonPrimitive.int }?.toSet() ?: emptySet()
                                session.subscriptions[id] = kinds
                                events.filter { kinds.isEmpty() || it.kind in kinds }.forEach { event ->
                                    send(Frame.Text("""["EVENT","$id",${event.json()}]"""))
                                }
                                send(Frame.Text("""["EOSE","$id"]"""))
                            }
                            "CLOSE" -> session.subscriptions.remove(message[1].jsonPrimitive.content)
                            "AUTH" -> send(Frame.Text("""["OK","${message[1].jsonObject["id"]?.jsonPrimitive?.content}",true,""]"""))
                        }
                    }
                } finally {
                    sessions -= session
                }
            }
        }
    }.start(wait = false)

    private val port = runBlocking { server.engine.resolvedConnectors().first().port }
    val url: String = "ws://127.0.0.1:$port"
    val published: List<NostrEvent> get() = events.toList()
    val requests: Int get() = requestCount

    suspend fun disconnectSubscribers() {
        sessions.forEach { it.closeSession() }
    }

    override fun close() = server.stop(1000, 1000)
}
