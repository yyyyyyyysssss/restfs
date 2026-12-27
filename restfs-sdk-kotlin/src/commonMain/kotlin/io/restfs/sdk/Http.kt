package io.restfs.sdk

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource
import kotlin.time.TimeMark
import kotlinx.serialization.json.*
import kotlin.random.Random

internal fun nonce() = Random.nextBytes(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal class Body(val type: String, val chunks: List<ByteArray>)
internal fun JsonObject.body() = Body("application/json", listOf(toString().encodeToByteArray()))
internal fun validateFilename(name: String) {
    require(name.length <= 512 && name.isNotBlank() && name.none { it.isISOControl() || it in "\"/\\" }) {
        "Invalid filename"
    }
}

internal fun form(data: ByteArray, name: String, type: String, fields: Map<String, String> = emptyMap()): Body {
    validateFilename(name)
    require(type.isNotBlank() && type.none { it.isISOControl() })
    val boundary = "restfs-" + nonce()
    val head = buildString {
        fields.forEach { (k, v) ->
            require(v.none { it.isISOControl() })
            append("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n")
        }
        append("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\n")
        append("Content-Type: $type\r\n\r\n")
    }
    return Body("multipart/form-data; boundary=$boundary",
        listOf(head.encodeToByteArray(), data, "\r\n--$boundary--\r\n".encodeToByteArray()))
}

class DownloadInfo(val status: Int, val etag: String?, val contentRange: String?, val length: Long?, val contentType: String? = null)
internal class Receiver(val start: (DownloadInfo) -> Unit, val write: (ByteArray, Int) -> Unit)
internal class Response(val status: Int, val text: String, val retryAfterMs: Long? = null, val location: String? = null)
internal class TransportFailure(cause: Throwable) : Exception(cause)

data class RetryEvent(val method: String, val status: Int?, val code: String, val attempt: Int, val delayMs: Long)

internal class Http(val config: ClientConfig) {
    val endpoint = config.endpoint.trimEnd('/')
    private val transport = Transport(config)
    fun close() = transport.close()

    private data class Scope(val space: String, val visibility: FileVisibility)
    private data class Cached(val value: UploadCapabilities, val saved: TimeMark)
    private val cached = mutableMapOf<Scope?, Cached>()
    private val capsLock = Mutex()

    suspend fun capabilities(auth: Credentials, grant: UploadAuth? = null, force: Boolean = false, space: String? = null): UploadCapabilities {
        if (space != null) {
            require(space.matches(Regex("[a-z][a-z0-9_-]{0,63}")))
            return request(auth, "GET", "/upload-capabilities?space=$space").capabilities()
        }
        suspend fun fetch() = request(auth, "GET", "/upload-capabilities").capabilities()
        // One APP per client. A grant restricts visible storage and changes the default visibility.
        if (config.capabilitiesTtlMs == 0L) return fetch()
        val scope = grant?.let {
            auth.get()
            val r = it.request
            Scope(r.space ?: "default", it.grantVisibility ?: return fetch())
        }
        return capsLock.withLock {
            val hit = cached[scope]
            if (!force && hit != null && hit.saved.elapsedNow().inWholeMilliseconds < config.capabilitiesTtlMs)
                return@withLock hit.value
            val result = fetch()
            if (cached.size >= 64 && scope !in cached) cached.remove(cached.keys.first())
            cached[scope] = Cached(result, TimeSource.Monotonic.markNow())
            result
        }
    }

    private suspend fun backoff(method: String, status: Int?, code: String, attempt: Int, after: Long? = null) {
        val base = minOf(8_000L, 500L shl attempt)
        val wait = maxOf(after ?: 0, base + Random.nextLong(base))
        config.onRetry?.let { callback ->
            runCatching { callback(RetryEvent(method, status, code, attempt + 1, wait)) }
        }
        delay(wait)
    }

    suspend fun request(
        auth: Credentials, method: String, path: String, body: Body? = null,
        headers: Map<String, String> = emptyMap(), signed: Boolean = false, receiver: Receiver? = null
    ): JsonObject {
        var refreshed = false
        var retries = 0
        var rejected: Credential? = null
        while (true) {
            val credential = auth.get(rejected)
            rejected = null
            val url = if (signed) credential.value else "$endpoint/api/v1$path"
            val outgoing = if (signed) headers else headers + ("Authorization" to "Bearer " + credential.value)
            val response = try {
                transport.send(method, url, outgoing, body, receiver)
            } catch (e: TransportFailure) {
                if (receiver != null || retries >= config.maxRetries) throw e
                backoff(method, null, "NETWORK", retries++)
                continue
            }
            if (response.status in 200..299) {
                return if (response.text.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(response.text).jsonObject
            }
            val error = runCatching { Json.parseToJsonElement(response.text).jsonObject }.getOrNull()
            val code = error?.opt("code") ?: "HTTP_" + response.status
            if (!refreshed && (response.status == 401 || signed && code == "INVALID_SIGNATURE")) {
                refreshed = true
                rejected = credential
                continue
            }
            val retryable = response.status in listOf(429, 502, 503, 504) || code == "UPLOAD_IN_PROGRESS" ||
                (response.status == 409 && method == "PUT" && (code == "PART_WRITE_IN_PROGRESS" ||
                    code == "CONFLICT" && error?.opt("message") in listOf("Part is being written", "Part write in progress")))
            if (!retryable || retries >= config.maxRetries)
                throw RestFsException(response.status, code, error?.opt("message") ?: code)
            backoff(method, response.status, code, retries++, response.retryAfterMs)
        }
    }
}
