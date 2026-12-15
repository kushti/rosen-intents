package p2pgate.rosen.trace

import p2pgate.rosen.offchain.TraceRecord

object TraceHtml {
    fun index(ids: List<String>): String = page("Rosen traces", "<h1>Rosen traces</h1><ul>${ids.joinToString("") { "<li><a href='/trace/${it.url()}'>${it.html()}</a></li>" }}</ul>")

    fun flow(flow: TraceFlow): String {
        val messages = flow.messages.keys.sortedWith(compareBy({ it.sentAt }, { it.messageId }))
        val sequence = messages.joinToString("\n") { "${it.sourceActor.html()} → ${it.destinationActor.html()}: ${it.messageType.html()} [${it.transport}]" }
        val timeline = flow.messages.entries.flatMap { (message, observations) ->
            observations.map { observation -> Triple(observation.recordedAt, observation.observationId, message to observation) }
        }.sortedWith(compareBy({ it.first }, { it.second })).joinToString("") { (_, _, pair) ->
            val (message, observation) = pair
            "<tr><td>${observation.recordedAt}</td><td>${observation.phase}</td><td>${observation.actor.html()}</td><td>${message.messageType.html()}</td><td>${observation.status.html()}</td><td>${(observation.error ?: "").html()}</td></tr>"
        }
        val details = messages.joinToString("") { message ->
            "<details><summary>${message.messageType.html()} — ${message.messageId.html()}</summary><dl>" +
                "<dt>Request</dt><dd>${(message.requestId ?: "").html()}</dd><dt>Parent</dt><dd>${(message.parentMessageId ?: "").html()}</dd>" +
                "<dt>Deal</dt><dd>${(message.dealId ?: "").html()}</dd><dt>Protocol object</dt><dd>${(message.protocolObjectId ?: "").html()}</dd>" +
                "<dt>Endpoint</dt><dd>${(message.endpoint ?: "").html()}</dd><dt>Payload hash</dt><dd>${message.payloadHash.html()}</dd>" +
                "<dt>Encrypted</dt><dd>${message.encrypted}</dd><dt>Payload</dt><dd><pre>${(message.payload ?: "[redacted]").html()}</pre></dd></dl></details>"
        }
        val graph = messages.joinToString("") { "<li>${it.sourceActor.html()} → ${it.destinationActor.html()}: <strong>${it.messageType.html()}</strong> → ${(flow.messages[it]?.lastOrNull()?.status ?: "missing").html()}</li>" }
        return page(
            "Trace ${flow.traceId}",
            "<h1>Trace ${flow.traceId.html()}</h1><p><a href='/v1/traces/${flow.traceId.url()}/export'>JSONL export</a></p>" +
                "<h2>Actor sequence</h2><pre>$sequence</pre><h2>Delivery and processing timeline</h2>" +
                "<table><tr><th>Time</th><th>Phase</th><th>Actor</th><th>Message</th><th>Status</th><th>Error</th></tr>$timeline</table>" +
                "<h2>Deal state graph</h2><ol>$graph</ol><h2>Messages</h2>$details",
        )
    }

    private fun page(title: String, body: String): String = """<!doctype html>
<html><head><meta charset="utf-8"><title>${title.html()}</title><style>
body{font:14px system-ui,sans-serif;max-width:1400px;margin:2rem auto;padding:0 1rem}table{border-collapse:collapse;width:100%}td,th{border:1px solid #ccc;padding:.35rem;text-align:left}pre{white-space:pre-wrap;overflow-wrap:anywhere;background:#f5f5f5;padding:1rem}details{margin:.6rem 0}dt{font-weight:bold}dd{margin-bottom:.4rem;overflow-wrap:anywhere}a{color:#0645ad}
</style></head><body>$body</body></html>"""
}

fun TraceFlow.exportJsonl(): String {
    val records = messages.entries.flatMap { (message, observations) -> observations.map { TraceRecord(message, it) } }
    return records.sortedWith(compareBy({ it.observation.recordedAt }, { it.observation.observationId }))
        .joinToString("\n") { kotlinx.serialization.json.Json.encodeToString(TraceRecord.serializer(), it) } + "\n"
}

private fun String.html(): String = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
private fun String.url(): String = java.net.URLEncoder.encode(this, Charsets.UTF_8)
