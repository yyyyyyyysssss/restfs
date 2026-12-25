package io.restfs.sdk

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

/** Blocking entry point for Java servers. Coroutine callers should use RestFsBackend.client. */
class BlockingRestFsClient @JvmOverloads constructor(
    endpoint: String,
    appId: String,
    appSecret: String,
    publicEndpoint: String = endpoint,
) : AutoCloseable {
    val backend = RestFsBackend(ClientConfig(endpoint), appId, appSecret, publicEndpoint)
    private val client get() = backend.client

    fun upload(path: Path) = runBlocking { client.upload(path) }
    fun upload(bytes: ByteArray, filename: String) = runBlocking { client.upload(bytes, filename) }
    fun upload(stream: InputStream, filename: String, contentType: String): FileMetadata {
        val temp = Files.createTempFile("restfs-", ".upload")
        try {
            Files.newOutputStream(temp).use { stream.copyTo(it) }
            val source = object : UploadSource by PathSource(temp) {
                override val filename = filename
            }
            return runBlocking { client.upload(source, UploadOptions(contentType = contentType)) }
        } finally {
            Files.deleteIfExists(temp)
        }
    }
    fun signedUrl(fileId: String, seconds: Int) = backend.signedUrl(LinkRequest(fileId), seconds).url
    @JvmOverloads
    fun signedUrl(request: LinkRequest, seconds: Int = 1800) = backend.signedUrl(request, seconds).url
    @JvmOverloads
    fun signedLink(request: LinkRequest, seconds: Int = 1800) = backend.signedUrl(request, seconds)
    @JvmOverloads
    fun createUploadGrant(
        subject: String, bucket: String, storageId: String, mode: UploadMode, maxSize: Long,
        grantId: String? = null, uploadId: String? = null, contentType: String? = null,
        visibility: FileVisibility = FileVisibility.PRIVATE, seconds: Int = 1800
    ) = backend.createUploadGrant(subject, bucket, storageId, mode, maxSize, grantId, uploadId, contentType, visibility, seconds)
    @JvmOverloads
    fun check(
        checksum: String,
        size: Long,
        bucket: String? = client.config.defaultBucket,
        storageId: String? = client.config.defaultStorageId,
    ) = runBlocking { client.check(checksum, size, bucket, storageId) }
    fun getFile(fileId: String) = runBlocking { client.getFile(fileId) }
    fun delete(fileId: String) = runBlocking { client.delete(fileId) }
    fun download(fileId: String, path: Path, resumable: Boolean) = runBlocking { client.download(fileId, path, resumable) }
    fun download(fileId: String, out: OutputStream) = runBlocking {
        client.download(fileId) { buffer, count -> out.write(buffer, 0, count) }
    }
    override fun close() = backend.close()
}
