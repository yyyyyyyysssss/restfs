package io.restfs.sdk

import io.ktor.client.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal expect fun platformClient(): HttpClient

internal fun HttpClientConfig<*>.configureRestFs() {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout)
}

// Reusable across retries. Do not concatenate the multipart envelope and the file.
internal class Payload(private val body: Body) : OutgoingContent.WriteChannelContent() {
    override val contentType = ContentType.parse(body.type)
    override val contentLength = body.chunks.sumOf { it.size.toLong() }
    override suspend fun writeTo(channel: ByteWriteChannel) {
        for (chunk in body.chunks) {
            currentCoroutineContext().ensureActive()
            channel.writeFully(chunk, 0, chunk.size)
        }
    }
}

internal class Transport(private val config: ClientConfig, storageFactory: () -> HttpClient = ::platformClient) {
    private val client = config.httpClient?.config { configureRestFs() } ?: platformClient()
    // A custom RestFS client can install authentication plugins or global headers.
    // Never let those intercept the object-store request.
    private val storage = lazy(storageFactory)
    fun close() {
        client.close()
        if (storage.isInitialized()) storage.value.close()
    }

    suspend fun send(method: String, url: String, headers: Map<String, String>, body: Body?, receiver: Receiver?): Response {
        val result = exchange(client, method, url, headers, body, receiver)
        if (receiver == null || method != "GET" || result.status != 302) return result
        val location = result.location ?: return result
        require(location.startsWith("https://", true) || location.startsWith("http://", true))
        val target = Url(location)
        require(target.protocol == URLProtocol.HTTPS ||
                target.protocol == URLProtocol.HTTP && Url(url).protocol == URLProtocol.HTTP)
        require(target.user == null && target.password == null)
        // Only a single download hop. The object store authenticates via the URL.
        return exchange(storage.value, "GET", location, headers.filterKeys { it == HttpHeaders.Range }, null, receiver)
    }

    private suspend fun exchange(client: HttpClient, method: String, url: String, headers: Map<String, String>,
                                 body: Body?, receiver: Receiver?): Response {
        try {
            val verb = HttpMethod.parse(method)
            val outgoing = headers
            val payload = body
            return client.prepareRequest(url) {
                this.method = verb
                outgoing.forEach { (k, v) -> header(k, v) }
                header(HttpHeaders.AcceptEncoding, "identity")
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    connectTimeoutMillis = config.connectTimeoutMs.toLong()
                    socketTimeoutMillis = config.responseTimeoutMs.toLong()
                }
                if (payload != null) setBody(Payload(payload))
            }.execute { response ->
                val status = response.status.value
                if (receiver != null && status == 302)
                    return@execute Response(status, "", location = response.headers[HttpHeaders.Location])
                if (receiver == null || status !in 200..299) {
                    val retryAfter = response.headers[HttpHeaders.RetryAfter]?.let { value ->
                        value.toLongOrNull()?.takeIf { it in 0..Long.MAX_VALUE / 1000 }?.times(1000)
                            ?: runCatching { value.fromHttpToGmtDate().timestamp - now() * 1000 }.getOrNull()
                    }
                    return@execute Response(status, response.bodyAsText(), retryAfter)
                }
                val length = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                receiver.start(
                    DownloadInfo(
                        status = status,
                        etag = response.headers[HttpHeaders.ETag],
                        contentRange = response.headers[HttpHeaders.ContentRange],
                        length = length,
                        contentType = response.headers[HttpHeaders.ContentType],
                    ),
                )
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
            currentCoroutineContext().ensureActive()
            if (receiver != null) throw e
            throw TransportFailure(e)
        }
    }
}
