package io.restfs.sdk

import kotlinx.coroutines.runBlocking
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random

fun main(args: Array<String>) = runBlocking {
    val base = args[0]
    val dir = Path.of(args[1])
    val config = ClientConfig(base, partSize = 1 shl 20, multipartThreshold = 2L shl 20)
    RestFsBackend(config, System.getenv("SDK_ID"), System.getenv("SDK_SECRET")).use { backend ->
        val client = backend.client
        val data = Random(4).nextBytes(1 shl 20)
        val simple = client.upload(data, "demo.bin")
        check(simple.size == data.size.toLong() && client.getFile(simple.id).filename == "demo.bin")
        check(client.check(sha256(data), simple.size, simple.bucket, simple.storageId).found)
        val dst = dir.resolve("download")
        val part = dir.resolve("download.${simple.id}.part")
        Files.write(part, data.copyOf(4096))
        Files.writeString(dir.resolve("${part.fileName}.etag"), "\"${simple.etag}\"")
        client.download(simple.id, dst, resumable = true)
        check(data.contentEquals(Files.readAllBytes(dst)))

        val path = dir.resolve("source.bin")
        Files.newOutputStream(path).use { out -> repeat(12) { out.write(data) }; out.write(1) }
        RestFsClient(config, uploadTokenProvider = { r ->
            backend.createUploadGrant("user", simple.bucket, simple.storageId, r.mode, r.size, r.grantId, r.uploadId,
                visibility = r.visibility ?: FileVisibility.PRIVATE)
        }, signedUrlProvider = { backend.signedUrl(it) }).use { mobile ->
            val out = ByteArrayOutputStream()
            mobile.download(simple.id) { bytes, n -> out.write(bytes, 0, n) }
            check(data.contentEquals(out.toByteArray()))
            var cp: UploadCheckpoint? = null
            val file = mobile.upload(path, UploadOptions(onCheckpoint = { cp = it }))
            client.download(file.id, dst)
            check(Files.mismatch(path, dst) == -1L)
            check(mobile.upload(path, checkpoint = requireNotNull(cp)).id == file.id)
            client.delete(file.id)
        }
        val grant = backend.createUploadGrant("user", "restfs", "LOCAL", UploadMode.SIMPLE, 1024)
        Files.writeString(dir.resolve("grant"), grant.token)
        HttpClient(OkHttp).use { shared ->
            RestFsClient(config.copy(httpClient = shared), signedUrlProvider = { backend.signedUrl(it) }).use {
                it.download(simple.id) { _, _ -> }
            }
            check(shared.get("$base/actuator/health").status == HttpStatusCode.OK)
        }
        client.delete(simple.id)
        println("Kotlin SDK integration passed")
    }
}
