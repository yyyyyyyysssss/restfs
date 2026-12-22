package io.restfs.sdk

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.*
import kotlinx.serialization.json.*
import kotlin.time.TimeSource

/** Implementations must support concurrent positional reads and return exactly count bytes. */
interface UploadSource {
    val filename: String
    val size: Long
    suspend fun read(offset: Long, count: Int): ByteArray
    suspend fun checksum(): String
}

internal class ByteArraySource(private val data: ByteArray, override val filename: String) : UploadSource {
    override val size = data.size.toLong()
    override suspend fun read(offset: Long, count: Int) =
        if (offset == 0L && count == data.size) data else data.copyOfRange(offset.toInt(), offset.toInt() + count)
    override suspend fun checksum() = sha256(data)
}

private suspend fun UploadSource.fingerprint(): String {
    val n = minOf(size, 65536).toInt()
    return sha256(read(0, n) + read(size - n, n))
}

internal suspend fun RestFsClient.transfer(source: UploadSource, options: UploadOptions, cp: UploadCheckpoint?, ready: suspend () -> Unit = {}): FileMetadata {
    ready()
    val size = source.size
    require(size >= 0 && source.filename.isNotBlank() && source.filename.none { it.isISOControl() })
    val saved = cp?.request
    if (saved != null) {
        require(saved.filename == source.filename && saved.size == size && saved.mode == UploadMode.MULTIPART &&
            saved.uploadId != null && (app != null || saved.grantId != null) && source.fingerprint() == cp.fingerprint) {
            "File or authorization changed since checkpoint"
        }
    }
    val initial = app?.let { capabilities() }
    val mode = saved?.mode ?: options.mode ?: if (size >= config.multipartThreshold ||
        size > (initial?.maxSimpleUploadSize ?: Int.MAX_VALUE.toLong())) UploadMode.MULTIPART else UploadMode.SIMPLE
    val request = saved ?: UploadRequest(source.filename, size, options.contentType, mode,
        options.bucket ?: config.defaultBucket, options.storageId ?: config.defaultStorageId,
        options.visibility ?: initial?.defaultVisibility ?: FileVisibility.PRIVATE)
    val auth = UploadAuth(request, app, uploadProvider)
    val caps = initial ?: http.request(auth.credentials, "GET", "/upload-capabilities").capabilities()
    require(size <= caps.maxFileSize)
    if (mode == UploadMode.SIMPLE && options.mode == null && size > caps.maxSimpleUploadSize)
        return transfer(source, options.copy(mode = UploadMode.MULTIPART), null, ready)
    val r = auth.request
    if (app == null) require(r.visibility == caps.defaultVisibility) { "Upload visibility differs from grant" }
    val key = options.idempotencyKey ?: nonce()
    require(key.length in 1..128 && key.all { it.code in 33..126 })
    val headers = mapOf("Idempotency-Key" to key)
    val checksum = if (options.deduplicate && cp == null) {
        trusted()
        val hash = source.checksum()
        val match = check(hash, size, r.bucket, r.storageId)
        if (match.found) {
            val file = getFile(requireNotNull(match.fileId))
            if (file.visibility == r.visibility) {
                options.onProgress(UploadProgress(size, size, 1, 1))
                return file
            }
        }
        hash
    } else null

    if (mode == UploadMode.SIMPLE) {
        require(size <= minOf(caps.maxSimpleUploadSize, Int.MAX_VALUE.toLong()))
        val fields = buildMap {
            put("visibility", r.visibility.name)
            r.storageId?.let { put("storageId", it) }; r.bucket?.let { put("bucket", it) }
        }
        ready()
        val file = permits.withPermit {
            val bytes = source.read(0, size.toInt())
            require(bytes.size.toLong() == size)
            http.request(auth.credentials, "POST", "/files", form(bytes, r.filename, r.contentType, fields),
                headers + ("X-Checksum-SHA256" to (checksum ?: sha256(bytes)))).file()
        }
        options.onProgress(UploadProgress(size, size, 1, 1))
        return file
    }

    require(size > 0)
    val fingerprint = cp?.fingerprint ?: source.fingerprint()
    suspend fun progress(uploadId: String) = http.request(auth.credentials, "GET", "/uploads/" + id(uploadId)).session()
    val session = if (saved != null) progress(requireNotNull(saved.uploadId)) else {
        val storage = r.storageId ?: caps.defaultStorageId
        val backend = caps.storages.first { it.storageId == storage }
        val partSize = maxOf((size - 1) / caps.maxParts + 1, backend.minPartSize.toLong(),
            minOf(config.partSize.toLong(), caps.maxPartSize))
        require(partSize <= caps.maxPartSize && partSize <= Int.MAX_VALUE)
        val input = buildJsonObject {
            put("filename", r.filename); put("contentType", r.contentType); put("totalSize", size)
            put("partSize", partSize); put("storageId", storage); put("visibility", r.visibility.name)
            r.bucket?.let { put("bucket", it) }; checksum?.let { put("checksum", it) }
        }
        http.request(auth.credentials, "POST", "/uploads", input.body(), headers).session()
    }
    auth.bind(session)
    require(session.partSize > 0 && session.totalParts.toLong() == (size - 1) / session.partSize + 1)
    options.onCheckpoint(UploadCheckpoint(auth.request, fingerprint))
    if (session.status in listOf("PENDING", "UPLOADING")) sendParts(auth.credentials, source, session, options, ready)

    var state = session
    val start = TimeSource.Monotonic.markNow()
    var wait = 200L
    while (state.status != "COMPLETED") {
        if (state.status !in listOf("PENDING", "UPLOADING", "MERGING", "RECOVERING"))
            throw RestFsException(0, state.errorCode ?: state.status)
        if (start.elapsedNow().inWholeMilliseconds > config.mergeTimeoutMs) throw RestFsException(0, "MERGE_TIMEOUT")
        delay(wait)
        wait = minOf(3000, wait * 2)
        state = progress(session.uploadId)
    }
    return requireNotNull(state.file)
}

private suspend fun RestFsClient.sendParts(auth: Credentials, source: UploadSource, s: UploadSession, options: UploadOptions, ready: suspend () -> Unit) =
    coroutineScope {
        val mutex = Mutex()
        var next = 1
        var completed = s.uploadedParts.size
        var bytes = s.uploadedBytes
        options.onProgress(UploadProgress(bytes, s.totalSize, completed, s.totalParts))
        repeat(minOf(s.totalParts, config.parallelism, config.globalParallelism)) {
            launch {
                while (true) {
                    val number = mutex.withLock {
                        while (next in s.uploadedParts) next++
                        next++
                    }
                    if (number > s.totalParts) break
                    val offset = (number - 1L) * s.partSize
                    val length = minOf(s.partSize.toLong(), s.totalSize - offset).toInt()
                    ready()
                    permits.withPermit {
                        ensureActive()
                        val data = source.read(offset, length)
                        require(data.size == length)
                        http.request(auth, "PUT", "/uploads/${s.uploadId}/parts/$number",
                            form(data, "part.bin", "application/octet-stream"), mapOf("X-Part-SHA256" to sha256(data)))
                    }
                    mutex.withLock {
                        bytes += length
                        completed++
                        options.onProgress(UploadProgress(bytes, s.totalSize, completed, s.totalParts))
                    }
                }
            }
        }
    }
