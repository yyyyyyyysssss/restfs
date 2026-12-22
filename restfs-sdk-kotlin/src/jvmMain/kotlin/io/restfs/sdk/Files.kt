package io.restfs.sdk

import java.io.*
import java.nio.file.*
import java.security.MessageDigest
import kotlinx.coroutines.*

class PathSource(private val path: Path) : UploadSource {
    override val filename = path.fileName.toString()
    override val size = Files.size(path)
    override suspend fun read(offset: Long, count: Int) = withContext(Dispatchers.IO) {
        RandomAccessFile(path.toFile(), "r").use { file ->
            file.seek(offset)
            ByteArray(count).also { file.readFully(it) }
        }
    }
    override suspend fun checksum() = withContext(Dispatchers.IO) {
        val hash = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use {
            val buffer = ByteArray(65536)
            while (true) {
                ensureActive()
                val count = it.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        hash.digest().hex()
    }
}

suspend fun RestFsClient.upload(path: Path, options: UploadOptions = UploadOptions(), checkpoint: UploadCheckpoint? = null) =
    withContext(Dispatchers.IO) { upload(PathSource(path), options, checkpoint) }

suspend fun RestFsClient.download(fileId: String, path: Path, resumable: Boolean = false) = withContext(Dispatchers.IO) {
    val part = path.resolveSibling(path.fileName.toString() + "." + id(fileId) + ".part")
    val tag = part.resolveSibling(part.fileName.toString() + ".etag")
    val offset = if (resumable && Files.exists(part) && Files.exists(tag)) Files.size(part) else 0
    val etag = if (offset > 0) tag.toFile().readText() else null
    RandomAccessFile(part.toFile(), "rw").use { output ->
        download(LinkRequest(fileId), offset, etag, onStart = { response ->
            if (response.status == 206) output.seek(offset) else output.setLength(0)
            if (response.etag == null) Files.deleteIfExists(tag) else tag.toFile().writeText(response.etag)
        }) { data, n -> output.write(data, 0, n) }
    }
    Files.move(part, path, StandardCopyOption.REPLACE_EXISTING)
    Files.deleteIfExists(tag)
    Unit
}
