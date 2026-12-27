package io.restfs.sdk

import java.io.*
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.serialization.encodeToString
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
private val file = """{"id":"$fileId","space":"default","filename":"a.bin","size":7,"visibility":"PRIVATE","contentUrl":"/content","createdAt":"now"}"""
private val parts = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
private val downloads = AtomicInteger()
private val expiredParts = AtomicInteger()
private val busy = AtomicInteger()
private var deleted = false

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

private suspend fun MockRequestHandleScope.fixture(request: HttpRequestData): HttpResponseData {
    val path = request.url.encodedPath.removePrefix("/api/v1/")
    val bearer = request.headers[HttpHeaders.Authorization]
    val method = request.method.value
    var status = 200
    var text = ""
    var contentRange: String? = null
    fun respondNow() = respond(text, HttpStatusCode.fromValue(status), headers {
        append("Content-Length", text.encodeToByteArray().size.toString())
        append("ETag", "\"tag\"")
        append("Content-Type", "application/octet-stream")
        if (status == 206) append("Content-Range", contentRange ?: "bytes 3-6/7")
    })
    if (request.url.host == "storage.test") {
        check(bearer == null && request.headers["Range"] == "bytes=2-4")
        check(request.url.encodedQuery == "sig=a%2Bb")
        status = 206
        contentRange = "bytes 2-4/7"
        text = "cde"
        return respondNow()
    }
    check(request.url.host == "sdk.test")
    if (path == "files/$fileId/content") {
        check(bearer != null)
        return respond("", HttpStatusCode.Found, headersOf("Location", "https://storage.test/o?sig=a%2Bb"))
    }
    if (path.startsWith("signed/")) {
        check(bearer == null)
        verify(path.substringAfter('/'), "DOWNLOAD", "restfs-download")
        if (downloads.incrementAndGet() == 1) {
            status = 403
            text = """{"code":"INVALID_SIGNATURE"}"""
        } else if (request.headers["Range"] == "bytes=3-") {
            check(request.headers["If-Range"] == "\"tag\"")
            status = 206
            contentRange = "bytes 3-6/7"
            text = "defg"
        } else if (request.headers["Range"] == "bytes=2-4") {
            status = 206
            contentRange = "bytes 2-4/7"
            text = "cde"
        } else text = "abcdefg"
        return respondNow()
    }
    val token = requireNotNull(bearer).removePrefix("Bearer ")
    if (path == "files/$fileId") {
        verify(token, "APP", "restfs-api")
        text = file
        return respondNow()
    }
    val claims = verify(token, "UPLOAD", "restfs-upload")
    val data = request.body.toByteArray().decodeToString()
    if (method == "PUT" || method == "POST") {
        check(request.body is Payload)
        check(request.body.contentLength == data.encodeToByteArray().size.toLong())
    }
    text = when {
        path == "upload-capabilities" -> """{"maxFileSize":100,"maxSimpleUploadSize":3,"maxPartSize":3,"maxParts":10,"defaultSpace":"default","spaces":[{"space":"default","minPartSize":1}]}"""
        path == "files" -> {
            check(data.contains("abc") && request.headers["X-Checksum-SHA256"] == sha256("abc".encodeToByteArray()))
            file.replace("\"size\":7", "\"size\":3")
        }
        path.contains("/parts/") -> {
            val n = path.substringAfterLast('/').toInt()
            if (claims.opt("uploadId") == null) {
                expiredParts.incrementAndGet()
                status = 401
                text = """{"code":"UNAUTHENTICATED"}"""
                return respondNow()
            }
            check(claims.str("uploadId") == uploadId)
            val chunk = "abcdefg".chunked(3)[n - 1]
            check(data.contains("\r\n\r\n$chunk\r\n") && request.headers["X-Part-SHA256"] == sha256(chunk.encodeToByteArray()))
            if (n == 1 && busy.getAndIncrement() == 0)
                return respond("""{"code":"PART_WRITE_IN_PROGRESS","message":"busy"}""", HttpStatusCode.Conflict)
            check(parts.add(n))
            "{}"
        }
        path == "uploads" || path == "uploads/$uploadId" -> {
            if (path == "uploads") check(method == "POST" && claims.opt("uploadId") == null)
            val done = parts.size == 3
            val phase = if (done) "COMPLETED" else "UPLOADING"
            val uploaded = if (done) 7 else 3
            """{"uploadId":"$uploadId","filename":"a.bin","space":"default","status":"$phase","totalSize":7,"partSize":3,"totalParts":3,"uploadedBytes":$uploaded,"uploadedParts":$parts,"expiresAt":"later","file":${if (done && !deleted) file else "null"}}"""
        }
        else -> error(path)
    }
    return respondNow()
}

fun main() = runBlocking {
    val injected = HttpClient(MockEngine { fixture(it) })
    val events = mutableListOf<RetryEvent>()
    val config = config.copy(httpClient = injected, onRetry = { events.add(it) })
    val calls = AtomicInteger()
    val credentials = Credentials { delay(5); Credential("token-" + calls.incrementAndGet(), now() + 600) }
    val original = credentials.get()
    coroutineScope { repeat(20) { launch(Dispatchers.Default) { check(credentials.get(original).value == "token-2") } } }
    check(calls.get() == 2)
    val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
    RestFsBackend(config, "imtp", encoded).use { backend ->
        check(backend.client.getFile(fileId).size == 7L)
        val key = LinkRequest(fileId)
        val direct = ByteArrayOutputStream()
        val privateClient = HttpClient(MockEngine {
            check(it.headers["X-Private"] == "private")
            fixture(it)
        }) {
            install(io.ktor.client.plugins.DefaultRequest) { header("X-Private", "private") }
        }
        val transport = Transport(config.copy(httpClient = privateClient)) {
            HttpClient(MockEngine {
                check(it.headers["X-Private"] == null)
                fixture(it)
            }) { configureRestFs() }
        }
        try {
            transport.send("GET", "https://sdk.test/api/v1/files/$fileId/content",
                mapOf("Authorization" to "Bearer app", "Range" to "bytes=2-4"), null,
                Receiver({ check(it.status == 206) }) { bytes, count -> direct.write(bytes, 0, count) })
        } finally {
            transport.close()
            privateClient.close()
        }
        check(direct.toString() == "cde")
        val thumb = backend.signedUrl(LinkRequest(fileId, ThumbnailSize.SMALL, ImageFormat.JPEG))
        check(thumb.url.endsWith("?thumbnail=small&format=jpg"))
        check(verify(thumb.url.substringAfter("/signed/").substringBefore('?'), "DOWNLOAD", "restfs-download").str("scope") == "SMALL-JPEG")
        check(runCatching { backend.signedUrl(key, 604801) }.isFailure)
        RestFsBackend(config, "imtp", encoded, publicEndpoint = "https://cdn.public.test").use { splitBackend ->
            val publicLink = splitBackend.signedUrl(LinkRequest(fileId, ThumbnailSize.MEDIUM), 600)
            check(publicLink.url.startsWith("https://cdn.public.test/api/v1/signed/") && publicLink.url.endsWith("?thumbnail=medium"))
            check(splitBackend.client.getFile(fileId).size == 7L)
        }
        var refreshed = 0
        var renewals = 0
        RestFsClient(config, uploadTokenProvider = { r ->
            if (r.uploadId != null) { check(r.grantId != null && r.uploadId == uploadId); renewals++ }
            backend.createUploadGrant("user", r.mode, 10, r.grantId, r.uploadId)
        }, signedUrlProvider = { refreshed++; backend.signedUrl(it) }).use { client ->
            check(runCatching { client.delete(fileId) }.isFailure)
            client.remember(key, backend.signedUrl(key))
            val out = ByteArrayOutputStream()
            client.download(key, 3, "\"tag\"") { bytes, count -> out.write(bytes, 0, count) }
            check(out.toString() == "defg")
            val boundedOut = ByteArrayOutputStream()
            var seenContentType: String? = null
            client.download(key, offset = 2, length = 3, onStart = { seenContentType = it.contentType }) { bytes, count ->
                boundedOut.write(bytes, 0, count)
            }
            check(boundedOut.toString() == "cde" && seenContentType == "application/octet-stream")
            client.download(fileId) { _, _ -> }
            check(refreshed == 1)
            check(client.upload("abc".encodeToByteArray(), "a.bin").size == 3L)
            parts.add(2)
            val source = ByteArraySource("abcdefg".encodeToByteArray(), "a.bin")
            var checkpoint: UploadCheckpoint? = null
            check(client.upload(source, UploadOptions(onCheckpoint = { checkpoint = it })).id == fileId)
            val json = Json.encodeToString(requireNotNull(checkpoint))
            check(Json.decodeFromString<UploadCheckpoint>(json) == checkpoint && "token" !in json)
            check(events.single().let { it.code == "PART_WRITE_IN_PROGRESS" && it.delayMs in 500..999 })
            check(parts == setOf(1, 2, 3) && expiredParts.get() >= 1 && renewals == 1)
            check(client.upload(source, checkpoint = requireNotNull(checkpoint)).id == fileId && renewals == 2)
            deleted = true
            val missing = runCatching { client.upload(source, checkpoint = checkpoint) }.exceptionOrNull()
            check(missing is RestFsException && missing.code == "FILE_DELETED")
            check(runCatching { client.upload(ByteArraySource(ByteArray(7), "a.bin"), checkpoint = checkpoint) }.isFailure)
        }
    }
    check(injected.coroutineContext.job.isActive)
    check(injected.engine.coroutineContext.job.isActive)
    injected.close()
    checkCapabilitiesAndVisibility(encoded)
    checkLogicalSpace(encoded)
    checkRetryAndCancellation()
    checkPauseDuringRead()
    println("RestFS contract checks passed")
}


private suspend fun checkLogicalSpace(secret: String) {
    val engine = MockEngine { req ->
        when (req.url.encodedPath) {
            "/api/v1/upload-capabilities" -> {
                check(req.url.parameters["space"] == "media")
                respond("""{"maxFileSize":100,"maxSimpleUploadSize":10,"maxPartSize":10,"maxParts":10,"spaces":[]}""")
            }
            "/api/v1/files" -> {
                val fields = req.body.toByteArray().decodeToString()
                check(fields.contains("\r\n\r\nmedia\r\n") && !fields.contains("storageId") && !fields.contains("bucket"))
                respond(file)
            }
            else -> error("Unexpected request")
        }
    }
    HttpClient(engine).use { injected ->
        RestFsBackend(config.copy(httpClient = injected), "imtp", secret).use { backend ->
            val grant = backend.createUploadGrant("user", mode = UploadMode.SIMPLE, maxSize = 10, space = "media")
            val payload = Json.parseToJsonElement(Base64.getUrlDecoder().decode(grant.token.split('.')[1]).decodeToString()).jsonObject
            check(payload["space"]?.jsonPrimitive?.content == "media" && "storageId" !in payload && "bucket" !in payload)
            check(backend.client.upload(byteArrayOf(1), "a.bin", UploadOptions(space = "media")).id == fileId)
        }
    }
}

private suspend fun checkCapabilitiesAndVisibility(secret: String) {
    val fetched = AtomicInteger()
    var visibility = FileVisibility.PUBLIC
    val engine = MockEngine { req ->
        when (req.url.encodedPath) {
            "/api/v1/upload-capabilities" -> {
                fetched.incrementAndGet()
                delay(10)
                respond("""{"maxFileSize":100,"maxSimpleUploadSize":10,"maxPartSize":10,"maxParts":10,"defaultVisibility":"$visibility","spaces":[]}""")
            }
            "/api/v1/files" -> {
                check(req.body.toByteArray().decodeToString().contains("\r\n\r\n$visibility\r\n"))
                respond(file.replace("PRIVATE", visibility.name))
            }
            else -> error("Unexpected request")
        }
    }
    HttpClient(engine).use { injected ->
        val cfg = config.copy(httpClient = injected)
        RestFsBackend(cfg, "imtp", secret).use { backend ->
            coroutineScope { repeat(10) { launch { backend.client.capabilities() } } }
            check(fetched.get() == 1)
            backend.client.capabilities(forceRefresh = true)
            check(fetched.get() == 2)
            var grants = 0
            RestFsClient(cfg, uploadTokenProvider = { r ->
                grants++
                backend.createUploadGrant("user", r.mode, 100, visibility = visibility)
            }).use { client ->
                for (name in listOf("a/b", "a\\b", "a\"b", "a".repeat(513), "  ", "a\n")) {
                    for (mode in UploadMode.entries)
                        check(runCatching { client.upload(byteArrayOf(1), name, UploadOptions(mode = mode)) }.isFailure)
                }
                check(grants == 0)
                repeat(2) { check(client.upload(byteArrayOf(1), "a.bin").visibility == FileVisibility.PUBLIC) }
                check(grants == 2 && fetched.get() == 3)
                val mismatch = runCatching {
                    client.upload(byteArrayOf(1), "a.bin", UploadOptions(visibility = FileVisibility.PRIVATE))
                }.exceptionOrNull()
                check(mismatch is IllegalArgumentException)
                visibility = FileVisibility.PRIVATE
                check(client.upload(byteArrayOf(1), "a.bin").visibility == visibility && fetched.get() == 4)
            }
        }
    }
}

private suspend fun checkRetryAndCancellation() = coroutineScope {
    val started = CompletableDeferred<Unit>()
    val cancelled = CompletableDeferred<Unit>()
    val attempts = AtomicInteger()
    HttpClient(MockEngine { req ->
        if (req.method == HttpMethod.Put) {
            val message = if (attempts.incrementAndGet() == 1) "Part is being written" else "Conflict"
            respond("""{"code":"CONFLICT","message":"$message"}""", HttpStatusCode.Conflict,
                headersOf(HttpHeaders.RetryAfter, "1"))
        } else {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
    }).use { injected ->
        val auth = Credentials { Credential("token", now() + 600) }
        val events = mutableListOf<RetryEvent>()
        val http = Http(config.copy(httpClient = injected, onRetry = { events.add(it) }))
        try {
            val conflict = runCatching { http.request(auth, "PUT", "/uploads/id/parts/1") }.exceptionOrNull()
            check(conflict is RestFsException && attempts.get() == 2 && events.single().delayMs == 1000L)
            val job = launch { http.request(auth, "GET", "/slow") }
            withTimeout(3000) {
                started.await()
                job.cancelAndJoin()
                cancelled.await()
            }
        } finally { http.close() }
    }
}

private suspend fun checkPauseDuringRead() = coroutineScope {
    val reading = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val sent = AtomicInteger()
    val source = object : UploadSource by ByteArraySource(byteArrayOf(1), "a.bin") {
        override suspend fun read(offset: Long, count: Int): ByteArray {
            reading.complete(Unit)
            release.await()
            return byteArrayOf(1)
        }
    }
    HttpClient(MockEngine { req ->
        if (req.method == HttpMethod.Get)
            respond("""{"maxFileSize":10,"maxSimpleUploadSize":3,"maxPartSize":3,"maxParts":10,"spaces":[]}""")
        else {
            sent.incrementAndGet()
            respond(file)
        }
    }).use { injected ->
        val cfg = config.copy(httpClient = injected, globalParallelism = 1)
        RestFsBackend(cfg, "imtp", Base64.getUrlEncoder().encodeToString(secret)).use { backend ->
            val client = backend.client
            val task = client.startUpload(this, source)
            withTimeout(3000) {
                reading.await()
                task.pause()
                release.complete(Unit)
                client.permits.acquire()
                client.permits.release()
                check(sent.get() == 0)
                task.resume()
                check(task.result.await().id == fileId && sent.get() == 1)
            }
        }
    }
}
