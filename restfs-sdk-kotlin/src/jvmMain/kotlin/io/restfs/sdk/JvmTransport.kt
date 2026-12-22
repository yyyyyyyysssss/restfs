package io.restfs.sdk

import kotlinx.coroutines.*
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.time.Instant

internal actual fun now() = Instant.now().epochSecond
internal actual fun epoch(instant: String) = Instant.parse(instant).epochSecond
internal fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal actual fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).hex()

internal actual class Transport actual constructor(private val config: ClientConfig) {
    @Volatile private var closed = false
    actual fun close() { closed = true }

    actual suspend fun send(method: String, url: String, headers: Map<String, String>, body: Body?, receiver: Receiver?) =
        withContext(Dispatchers.IO) {
            check(!closed) { "Client is closed" }
            val connection = URI.create(url).toURL().openConnection() as HttpURLConnection
            try {
                with(connection) {
                    instanceFollowRedirects = false
                    connectTimeout = config.connectTimeoutMs
                    readTimeout = config.responseTimeoutMs
                    requestMethod = method
                    setRequestProperty("Accept-Encoding", "identity")
                    headers.forEach { (k, v) -> setRequestProperty(k, v) }
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", body.type)
                        setFixedLengthStreamingMode(body.chunks.sumOf { it.size.toLong() })
                        outputStream.use { out -> body.chunks.forEach { out.write(it) } }
                    }
                    val status = responseCode
                    if (status !in 200..299)
                        return@withContext Response(status, errorStream?.bufferedReader()?.use { it.readText() }.orEmpty())
                    if (receiver == null)
                        return@withContext Response(status, inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
                    val length = getHeaderField("Content-Length")?.toLongOrNull()
                    receiver.start(DownloadInfo(status, getHeaderField("ETag"), getHeaderField("Content-Range"), length))
                    var total = 0L
                    inputStream.use { stream ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = stream.read(buffer)
                            if (n < 0) break
                            receiver.write(buffer, n)
                            total += n
                        }
                    }
                    if (length != null && length != total) throw IOException("Incomplete file")
                    Response(status, "")
                }
            } catch (e: IOException) {
                throw TransportFailure(e)
            } finally {
                connection.disconnect()
            }
        }
}
