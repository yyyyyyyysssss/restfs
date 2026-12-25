package io.restfs.sdk

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal expect fun now(): Long
internal expect fun epoch(instant: String): Long
internal expect fun sha256(data: ByteArray): String

internal class Credential(val value: String, expires: Long) {
    private val refresh = expires - ((expires - now()) / 5).coerceIn(0, 60)
    init { require(value.isNotBlank() && '\r' !in value && '\n' !in value && expires > now()) }
    fun fresh() = now() < refresh
}

// A rejected request invalidates only the credential it actually used.
internal class Credentials(private val renew: suspend () -> Credential) {
    private val mutex = Mutex()
    private var cached: Credential? = null
    suspend fun get(rejected: Credential? = null): Credential = mutex.withLock {
        cached?.takeIf { it !== rejected && it.fresh() } ?: renew().also { cached = it }
    }
}

internal class UploadAuth(
    initial: UploadRequest, app: Credentials?, provider: (suspend (UploadRequest) -> UploadGrant)?
) {
    var grantVisibility: FileVisibility? = null
        private set
    var request = initial
        private set
    val credentials = app ?: Credentials {
        val r = request
        val grant = requireNotNull(provider) { "Upload provider required" }(r)
        require(grant.mode == r.mode && grant.maxSize >= r.size && grant.grantId.isNotBlank()
            && (r.grantId == null || grant.grantId == r.grantId)
            && (grant.uploadId == null || grant.uploadId == r.uploadId)
            && (r.storageId == null || r.storageId == grant.storageId)
            && (r.visibility == null || grant.visibility == null || r.visibility == grant.visibility)
            && (r.bucket == null || r.bucket == grant.bucket)) { "Upload scope changed" }
        val credential = Credential(grant.token, epoch(grant.expiresAt))
        grantVisibility = grant.visibility
        request = r.copy(bucket = grant.bucket, storageId = grant.storageId, grantId = grant.grantId,
            visibility = r.visibility ?: grant.visibility)
        credential
    }

    fun resolveVisibility(default: FileVisibility, granted: Boolean): FileVisibility {
        val value = request.visibility ?: default
        require(!granted || value == default) { "Upload visibility differs from grant" }
        request = request.copy(visibility = value)
        return value
    }

    fun bind(session: UploadSession) {
        require(session.filename == request.filename && session.totalSize == request.size &&
            (request.uploadId == null || request.uploadId == session.uploadId) &&
            (request.bucket == null || request.bucket == session.bucket) &&
            (request.storageId == null || request.storageId == session.storageId)) { "Session mismatch" }
        request = request.copy(uploadId = session.uploadId, bucket = session.bucket, storageId = session.storageId)
    }
}
