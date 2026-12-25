package io.restfs.sdk

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.jvm.JvmOverloads

data class ClientConfig @JvmOverloads constructor(
    val endpoint: String, val partSize: Int = 8 shl 20, val multipartThreshold: Long = 16L shl 20,
    val parallelism: Int = 4, val globalParallelism: Int = 16, val maxRetries: Int = 3,
    val connectTimeoutMs: Int = 5000, val responseTimeoutMs: Int = 60000, val mergeTimeoutMs: Long = 600000,
    val defaultBucket: String? = null, val defaultStorageId: String? = null,
    val httpClient: io.ktor.client.HttpClient? = null, val capabilitiesTtlMs: Long = 300_000,
    val onRetry: ((RetryEvent) -> Unit)? = null
) {
    init {
        require(endpoint.matches(Regex("""https?://[a-zA-Z0-9.\-:\[\]]+(/[a-zA-Z0-9._~/-]*)?""")))
        require(partSize > 0 && multipartThreshold > 0 && parallelism > 0 && globalParallelism > 0)
        require(capabilitiesTtlMs >= 0 && maxRetries in 0..10 && connectTimeoutMs > 0 && responseTimeoutMs > 0 && mergeTimeoutMs > 0)
    }
}

class RestFsClient internal constructor(
    internal val config: ClientConfig, internal val app: Credentials?,
    internal val uploadProvider: (suspend (UploadRequest) -> UploadGrant)?,
    private val linkProvider: (suspend (LinkRequest) -> SignedLink)?
) : AutoCloseable {
    constructor(
        config: ClientConfig, uploadTokenProvider: (suspend (UploadRequest) -> UploadGrant)? = null,
        signedUrlProvider: (suspend (LinkRequest) -> SignedLink)? = null
    ) : this(config, null, uploadTokenProvider, signedUrlProvider) {
        require(uploadTokenProvider != null || signedUrlProvider != null)
    }

    internal val http = Http(config)
    internal val permits = Semaphore(config.globalParallelism)
    internal fun trusted() = requireNotNull(app) { "Trusted application credentials required" }
    private val links = mutableMapOf<LinkRequest, Credentials>()
    private val lock = Mutex()

    private fun link(key: LinkRequest, initial: SignedLink? = null): Credentials {
        var pending = initial
        return Credentials {
            val value = pending?.takeIf { epoch(it.expiresAt) > now() }
                ?: requireNotNull(linkProvider) { "Signed URL provider required" }(key)
            pending = null
            val prefix = http.endpoint + "/api/v1/signed/"
            require(value.url.startsWith(prefix) && value.url.substring(prefix.length).substringBefore('?')
                .matches(Regex("""[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+""")))
            require(value.url.substringAfter('?', "") == key.query.removePrefix("?"))
            Credential(value.url, epoch(value.expiresAt))
        }
    }

    private fun cache(key: LinkRequest, value: Credentials): Credentials {
        if (links.size >= 512 && key !in links) links.remove(links.keys.first())
        links[key] = value
        return value
    }

    /** Seed links delivered with a message page without calling the provider again. */
    suspend fun remember(key: LinkRequest, value: SignedLink) {
        lock.withLock { cache(key, link(key, value)) }
    }

    suspend fun storages(): StorageOptions {
        val json = http.request(trusted(), "GET", "/storages")
        return StorageOptions(json.opt("defaultStorageId"), json.getValue("storageIds").jsonArray.map { it.jsonPrimitive.content }.toSet())
    }
    suspend fun capabilities(forceRefresh: Boolean = false) =
        http.capabilities(trusted(), null, forceRefresh)
    suspend fun getFile(fileId: String) = http.request(trusted(), "GET", "/files/" + id(fileId)).file()
    suspend fun delete(fileId: String) { http.request(trusted(), "DELETE", "/files/" + id(fileId)) }
    suspend fun check(checksum: String, size: Long, bucket: String? = config.defaultBucket,
                      storageId: String? = config.defaultStorageId): FileMatch {
        val json = http.request(trusted(), "POST", "/files/check", buildJsonObject {
            put("checksum", checksum); put("size", size)
            bucket?.let { put("bucket", it) }; storageId?.let { put("storageId", it) }
        }.body())
        return FileMatch(json.str("found").toBooleanStrict(), json.opt("fileId"))
    }

    suspend fun progress(uploadId: String) = http.request(trusted(), "GET", "/uploads/" + id(uploadId)).session()
    suspend fun cancel(uploadId: String) { http.request(trusted(), "DELETE", "/uploads/" + id(uploadId)) }
    suspend fun cancel(checkpoint: UploadCheckpoint) {
        val r = checkpoint.request
        val auth = UploadAuth(r, app, uploadProvider)
        http.request(auth.credentials, "DELETE", "/uploads/" + id(requireNotNull(r.uploadId)))
    }

    /** The buffer is reused. Consume the first count bytes before returning. */
    suspend fun download(
        key: LinkRequest, offset: Long = 0, etag: String? = null, length: Long? = null,
        onStart: (DownloadInfo) -> Unit = {}, write: (buffer: ByteArray, count: Int) -> Unit
    ) {
        require(offset >= 0 && (length == null || length > 0))
        require(length != null || offset == 0L || !etag.isNullOrBlank())
        val headers = buildMap {
            if (length != null) {
                put("Range", "bytes=$offset-${offset + length - 1}")
                if (!etag.isNullOrBlank()) {
                    require(etag.none { it.isISOControl() })
                    put("If-Range", etag)
                }
            } else if (offset > 0L) {
                require(etag!!.none { it.isISOControl() })
                put("Range", "bytes=$offset-")
                put("If-Range", etag)
            }
        }
        val auth = app ?: lock.withLock { links[key] ?: cache(key, link(key)) }
        val receiver = Receiver({ info ->
            if (info.status == 206) {
                val range = Regex("""bytes (\d+)-(\d+)/(\d+)""").matchEntire(info.contentRange.orEmpty())?.groupValues
                require(range != null)
                val start = range[1].toLong()
                val end = range[2].toLong()
                val total = range[3].toLong()
                val expectedEnd = if (length == null) total - 1 else minOf(offset + length - 1, total - 1)
                require((length != null || offset > 0) &&
                    (etag.isNullOrBlank() || info.etag == etag) &&
                    start == offset && end == expectedEnd && info.length == end - start + 1)
            } else require(info.status == 200)
            onStart(info)
        }, write)
        http.request(auth, "GET", "/files/${key.fileId}/content" + key.query,
            headers = headers, signed = app == null, receiver = receiver)
    }

    suspend fun download(fileId: String, write: (ByteArray, Int) -> Unit) = download(LinkRequest(fileId), write = write)
    suspend fun upload(data: ByteArray, filename: String, options: UploadOptions = UploadOptions()) =
        upload(ByteArraySource(data, filename), options)
    suspend fun upload(source: UploadSource, options: UploadOptions = UploadOptions(), checkpoint: UploadCheckpoint? = null) =
        transfer(source, options, checkpoint)
    override fun close() { http.close() }
}
