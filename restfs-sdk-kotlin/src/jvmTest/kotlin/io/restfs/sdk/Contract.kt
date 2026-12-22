package io.restfs.sdk

import java.io.*
import java.net.*
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private val fileId = "f".repeat(22)
private val uploadId = "u".repeat(22)
private val config = ClientConfig("https://sdk.test", partSize = 3, multipartThreshold = 4)
private val secret = ByteArray(32) { it.toByte() }
private val file = """{"id":"$fileId","bucket":"b","storageId":"LOCAL","filename":"a.bin","size":7,"visibility":"PRIVATE","contentUrl":"/content","createdAt":"now"}"""
private val parts = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
private val downloads = AtomicInteger()
private val expiredParts = AtomicInteger()

private fun verify(token: String, type: String, audience: String): JsonObject {
    val (head, payload, signature) = token.split('.')
    val decoder = Base64.getUrlDecoder()
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret, "HmacSHA256"))
    check(mac.doFinal("$head.$payload".encodeToByteArray()).contentEquals(decoder.decode(signature)))
    val header = Json.parseToJsonElement(decoder.decode(head).decodeToString()).jsonObject
    check(header.str("kid") == "imtp" && header.str("alg") == "HS256" && header.str("typ") == "JWT")
    val claims = Json.parseToJsonElement(decoder.decode(payload).decodeToString()).jsonObject
    check(claims.str("iss") == "imtp" && claims.str("type") == type && claims.str("aud") == audience)
    return claims
}

// A dedicated test JVM intercepts only synthetic HTTPS requests. No server or secret is needed.
private class Fixture(url: URL) : HttpURLConnection(url) {
    private val out = ByteArrayOutputStream()
    private var status = 200
    private var text = ""
    override fun usingProxy() = false
    override fun connect() {}
    override fun disconnect() {}
    override fun getOutputStream() = out
    override fun getInputStream() = text.byteInputStream()
    override fun getErrorStream() = text.byteInputStream()
    override fun getHeaderField(name: String?) = when (name) {
        "Content-Length" -> text.length.toString()
        "ETag" -> "\"tag\""
        "Content-Range" -> if (status == 206) "bytes 3-6/7" else null
        else -> null
    }
    override fun getResponseCode(): Int {
        val path = url.path.removePrefix("/api/v1/")
        val bearer = getRequestProperty("Authorization")
        check(url.host == "sdk.test")
        if (path.startsWith("signed/")) {
            check(bearer == null)
            verify(path.substringAfter('/'), "DOWNLOAD", "restfs-download")
            if (downloads.incrementAndGet() == 1) {
                status = 403
                text = """{"code":"INVALID_SIGNATURE"}"""
            } else if (getRequestProperty("Range") == "bytes=3-") {
                check(getRequestProperty("If-Range") == "\"tag\"")
                status = 206
                text = "defg"
            } else text = "abcdefg"
            return status
        }
        val token = requireNotNull(bearer).removePrefix("Bearer ")
        if (path == "files/$fileId") {
            verify(token, "APP", "restfs-api")
            text = file
            return status
        }
        val claims = verify(token, "UPLOAD", "restfs-upload")
        val data = out.toString("UTF-8")
        text = when {
            path == "upload-capabilities" -> """{"maxFileSize":100,"maxSimpleUploadSize":3,"maxPartSize":3,"maxParts":10,"storages":[{"storageId":"LOCAL","minPartSize":1}]}"""
            path == "files" -> {
                check(data.contains("abc") && getRequestProperty("X-Checksum-SHA256") == sha256("abc".encodeToByteArray()))
                file.replace("\"size\":7", "\"size\":3")
            }
            path.contains("/parts/") -> {
                val n = path.substringAfterLast('/').toInt()
                if (claims.opt("uploadId") == null) {
                    expiredParts.incrementAndGet()
                    status = 401
                    text = """{"code":"UNAUTHENTICATED"}"""
                    return status
                }
                check(claims.str("uploadId") == uploadId)
                val chunk = "abcdefg".chunked(3)[n - 1]
                check(data.contains("\r\n\r\n$chunk\r\n") && getRequestProperty("X-Part-SHA256") == sha256(chunk.encodeToByteArray()))
                check(parts.add(n))
                "{}"
            }
            path == "uploads" || path == "uploads/$uploadId" -> {
                if (path == "uploads") check(method == "POST" && claims.opt("uploadId") == null)
                val done = parts.size == 3
                val phase = if (done) "COMPLETED" else "UPLOADING"
                val uploaded = if (done) 7 else 3
                """{"uploadId":"$uploadId","filename":"a.bin","bucket":"b","storageId":"LOCAL","status":"$phase","totalSize":7,"partSize":3,"totalParts":3,"uploadedBytes":$uploaded,"uploadedParts":$parts,"expiresAt":"later","file":${if (done) file else "null"}}"""
            }
            else -> error(path)
        }
        return status
    }
}

fun main() = runBlocking {
    URL.setURLStreamHandlerFactory { protocol ->
        if (protocol != "https") null else object : URLStreamHandler() {
            override fun openConnection(url: URL): URLConnection = Fixture(url)
        }
    }
    val calls = AtomicInteger()
    val credentials = Credentials { delay(5); Credential("token-" + calls.incrementAndGet(), now() + 600) }
    val original = credentials.get()
    coroutineScope { repeat(20) { launch(Dispatchers.Default) { check(credentials.get(original).value == "token-2") } } }
    check(calls.get() == 2)
    val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
    RestFsBackend(config, "imtp", encoded).use { backend ->
        check(backend.client.getFile(fileId).size == 7L)
        val key = LinkRequest(fileId)
        val thumb = backend.signedUrl(LinkRequest(fileId, ThumbnailSize.SMALL, ImageFormat.JPEG))
        check(thumb.url.endsWith("?thumbnail=small&format=jpg"))
        check(verify(thumb.url.substringAfter("/signed/").substringBefore('?'), "DOWNLOAD", "restfs-download").str("scope") == "SMALL-JPEG")
        check(runCatching { backend.signedUrl(key, 604801) }.isFailure)
        var refreshed = 0
        var renewals = 0
        RestFsClient(config, uploadTokenProvider = { r ->
            if (r.uploadId != null) { check(r.grantId != null && r.uploadId == uploadId); renewals++ }
            backend.createUploadGrant("user", "b", "LOCAL", r.mode, 10, r.grantId, r.uploadId)
        }, signedUrlProvider = { refreshed++; backend.signedUrl(it) }).use { client ->
            check(runCatching { client.delete(fileId) }.isFailure)
            client.remember(key, backend.signedUrl(key))
            val out = ByteArrayOutputStream()
            client.download(key, 3, "\"tag\"") { bytes, count -> out.write(bytes, 0, count) }
            check(out.toString() == "defg")
            client.download(fileId) { _, _ -> }
            check(refreshed == 1)
            check(client.upload("abc".encodeToByteArray(), "a.bin").size == 3L)
            parts.add(2)
            val source = ByteArraySource("abcdefg".encodeToByteArray(), "a.bin")
            var checkpoint: UploadCheckpoint? = null
            check(client.upload(source, UploadOptions(onCheckpoint = { checkpoint = it })).id == fileId)
            check(parts == setOf(1, 2, 3) && expiredParts.get() >= 1 && renewals == 1)
            check(client.upload(source, checkpoint = requireNotNull(checkpoint)).id == fileId && renewals == 2)
            check(runCatching { client.upload(ByteArraySource(ByteArray(7), "a.bin"), checkpoint = checkpoint) }.isFailure)
        }
    }
    println("RestFS contract checks passed")
}
