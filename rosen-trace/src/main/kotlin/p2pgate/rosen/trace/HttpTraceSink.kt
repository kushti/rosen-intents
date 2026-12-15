package p2pgate.rosen.trace

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import p2pgate.rosen.offchain.TraceRecord
import p2pgate.rosen.offchain.TraceSink

class HttpTraceSink(
    private val collectorUrl: String,
    private val bearerToken: String,
    private val client: HttpClient = HttpClient(CIO) { install(ContentNegotiation) { json() } },
) : TraceSink {
    override fun record(record: TraceRecord) = runBlocking {
        client.post(collectorUrl) {
            header("Authorization", "Bearer $bearerToken")
            contentType(ContentType.Application.Json)
            setBody(record)
        }
        Unit
    }
}
