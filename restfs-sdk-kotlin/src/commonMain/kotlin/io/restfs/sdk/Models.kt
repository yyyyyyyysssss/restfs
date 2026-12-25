package io.restfs.sdk

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.jvm.JvmOverloads

@Serializable
enum class UploadMode { SIMPLE, MULTIPART }
@Serializable
enum class FileVisibility { PRIVATE, PUBLIC }
enum class ThumbnailSize { SMALL, MEDIUM, LARGE }
enum class ImageFormat { JPEG, PNG, GIF, BMP, TIFF, WBMP }

data class FileMetadata(
    val id: String, val bucket: String, val storageId: String, val filename: String,
    val contentType: String?, val size: Long, val etag: String?, val checksumAlgorithm: String?,
    val checksum: String?, val createdAt: String, val visibility: FileVisibility, val contentUrl: String
)
data class StorageOptions(val defaultStorageId: String?, val storageIds: Set<String>)
data class FileMatch(val found: Boolean, val fileId: String?)
data class Backend(val storageId: String, val minPartSize: Int)
data class UploadCapabilities(
    val maxFileSize: Long, val maxSimpleUploadSize: Long, val maxPartSize: Long,
    val maxParts: Int, val defaultStorageId: String?, val defaultVisibility: FileVisibility,
    val storages: List<Backend>
)
data class UploadSession(
    val uploadId: String, val bucket: String, val storageId: String, val status: String,
    val totalParts: Int, val totalSize: Long, val uploadedBytes: Long, val uploadedParts: Set<Int>,
    val file: FileMetadata?, val expiresAt: String, val partSize: Int, val filename: String,
    val contentType: String?, val checksum: String?, val errorCode: String?
)
@Serializable
data class UploadRequest(
    val filename: String, val size: Long, val contentType: String, val mode: UploadMode,
    val bucket: String?, val storageId: String?, val visibility: FileVisibility? = null,
    val grantId: String? = null, val uploadId: String? = null
)
class UploadGrant(
    val token: String, val grantId: String, val bucket: String, val storageId: String,
    val mode: UploadMode, val maxSize: Long, val expiresAt: String, val uploadId: String? = null,
    val visibility: FileVisibility? = null
)
data class LinkRequest @JvmOverloads constructor(
    val fileId: String,
    val thumbnail: ThumbnailSize? = null,
    val format: ImageFormat? = null,
) {
    init { id(fileId); require(thumbnail != null || format == null) }
    internal val query: String get() = when {
        thumbnail == null -> ""
        format == null -> "?thumbnail=" + thumbnail.name.lowercase()
        else -> "?thumbnail=" + thumbnail.name.lowercase() + "&format=" +
            if (format == ImageFormat.JPEG) "jpg" else format.name.lowercase()
    }
}
class SignedLink(val url: String, val expiresAt: String)
@Serializable
data class UploadCheckpoint(val request: UploadRequest, val fingerprint: String)
data class UploadProgress(val uploadedBytes: Long, val totalBytes: Long, val completedParts: Int, val totalParts: Int) {
    val percent get() = if (totalBytes == 0L) 100.0 else 100.0 * uploadedBytes / totalBytes
}
data class UploadOptions(
    val contentType: String = "application/octet-stream", val bucket: String? = null,
    val storageId: String? = null, val visibility: FileVisibility? = null,
    val mode: UploadMode? = null, val idempotencyKey: String? = null, val deduplicate: Boolean = false,
    val onCheckpoint: (UploadCheckpoint) -> Unit = {}, val onProgress: (UploadProgress) -> Unit = {}
)
class RestFsException(val status: Int, val code: String, message: String = code) : Exception(message)

internal fun id(value: String) = value.also { require(it.matches(Regex("[A-Za-z0-9_-]{22}"))) { "Invalid ID" } }
internal fun JsonObject.opt(key: String) = get(key)?.jsonPrimitive?.contentOrNull
internal fun JsonObject.str(key: String) = opt(key) ?: error("Missing $key")
internal fun JsonObject.file() = FileMetadata(
    id(str("id")), str("bucket"), str("storageId"), str("filename"), opt("contentType"), str("size").toLong(),
    opt("etag"), opt("checksumAlgorithm"), opt("checksum"), str("createdAt"),
    FileVisibility.valueOf(str("visibility")), str("contentUrl")
)
internal fun JsonObject.session() = UploadSession(
    id(str("uploadId")), str("bucket"), str("storageId"), str("status"), str("totalParts").toInt(),
    str("totalSize").toLong(), str("uploadedBytes").toLong(),
    getValue("uploadedParts").jsonArray.map { it.jsonPrimitive.int }.toSet(),
    (get("file") as? JsonObject)?.file(), str("expiresAt"), str("partSize").toInt(), str("filename"),
    opt("contentType"), opt("checksum"), opt("errorCode")
)
internal fun JsonObject.capabilities() = UploadCapabilities(
    str("maxFileSize").toLong(), str("maxSimpleUploadSize").toLong(), str("maxPartSize").toLong(),
    str("maxParts").toInt(), opt("defaultStorageId"), FileVisibility.valueOf(opt("defaultVisibility") ?: "PRIVATE"),
    getValue("storages").jsonArray.map { Backend(it.jsonObject.str("storageId"), it.jsonObject.str("minPartSize").toInt()) }
)
