package io.restfs.sdk

import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlin.random.Random

internal fun nonce() = Random.nextBytes(16).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal class Body(val type: String, val chunks: List<ByteArray>)
internal fun JsonObject.body() = Body("application/json", listOf(toString().encodeToByteArray()))
internal fun form(data: ByteArray, name: String, type: String, fields: Map<String, String> = emptyMap()): Body {
    require(name.isNotBlank() && name.none { it.isISOControl() || it in "\"/\\" })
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

class DownloadInfo(val status: Int, val etag: String?, val contentRange: String?, val length: Long?)
internal class Receiver(val start: (DownloadInfo) -> Unit, val write: (ByteArray, Int) -> Unit)
internal class Response(val status: Int, val text: String)
internal class TransportFailure(cause: Throwable) : Exception(cause)
internal expect class Transport(config: ClientConfig) {
    suspend fun send(method: String, url: String, headers: Map<String, String>, body: Body?, receiver: Receiver?): Response
    fun close()
}

internal class Http(val config: ClientConfig) {
    val endpoint = config.endpoint.trimEnd('/')
    private val transport = Transport(config)
    fun close() = transport.close()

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
                delay(150L shl retries++)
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
                (response.status == 409 && method == "PUT" && error?.opt("message") == "Part write in progress")
            if (!retryable || retries >= config.maxRetries)
                throw RestFsException(response.status, code, error?.opt("message") ?: code)
            delay(150L shl retries++)
        }
    }
}
