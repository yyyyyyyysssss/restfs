package io.restfs.sdk

import io.ktor.client.*
import io.ktor.client.engine.darwin.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.Clock
import kotlinx.datetime.Instant
import okio.ByteString.Companion.toByteString

internal actual fun now() = Clock.System.now().epochSeconds
internal actual fun epoch(instant: String) = Instant.parse(instant).epochSeconds
internal actual fun sha256(data: ByteArray) = data.toByteString().sha256().hex()

internal actual class Transport actual constructor(config: ClientConfig) {
    private val client = HttpClient(Darwin) {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = config.connectTimeoutMs.toLong()
            socketTimeoutMillis = config.responseTimeoutMs.toLong()
        }
    }
    actual fun close() = client.close()

    actual suspend fun send(method: String, url: String, headers: Map<String, String>, body: Body?, receiver: Receiver?): Response {
        try {
            val outgoing = headers
            val verb = HttpMethod.parse(method)
            val payload = body
            return client.prepareRequest(url) {
                this.method = verb
                outgoing.forEach { (k, v) -> header(k, v) }
                header(HttpHeaders.AcceptEncoding, "identity")
                if (payload != null) {
                    contentType(ContentType.parse(payload.type))
                    val bytes = ByteArray(payload.chunks.sumOf { it.size })
                    var offset = 0
                    for (chunk in payload.chunks) {
                        chunk.copyInto(bytes, offset)
                        offset += chunk.size
                    }
                    setBody(bytes)
                }
            }.execute { response ->
                val status = response.status.value
                if (receiver == null || status !in 200..299) return@execute Response(status, response.bodyAsText())
                val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                receiver.start(DownloadInfo(status, response.headers[HttpHeaders.ETag], response.headers[HttpHeaders.ContentRange], length))
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (count > 0) receiver.write(buffer, count)
                    total += count
                }
                check(length == null || total == length) { "Incomplete file" }
                Response(status, "")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (receiver != null) throw e
            throw TransportFailure(e)
        }
    }
}
