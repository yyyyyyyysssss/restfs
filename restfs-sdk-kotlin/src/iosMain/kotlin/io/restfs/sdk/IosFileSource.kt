package io.restfs.sdk

import kotlinx.coroutines.*
import okio.Buffer
import okio.FileSystem
import okio.HashingSource
import okio.Path.Companion.toPath

/** A sandbox file or an already-authorized local copy of a media asset. */
class IosFileSource(path: String) : UploadSource {
    private val file = path.toPath()
    override val filename = file.name
    override val size = requireNotNull(FileSystem.SYSTEM.metadata(file).size)

    override suspend fun read(offset: Long, count: Int) = withContext(Dispatchers.Default) {
        FileSystem.SYSTEM.openReadOnly(file).use { handle ->
            val data = ByteArray(count)
            var done = 0
            while (done < count) {
                ensureActive()
                val n = handle.read(offset + done, data, done, count - done)
                check(n > 0) { "Unexpected end of file" }
                done += n
            }
            data
        }
    }

    override suspend fun checksum() = withContext(Dispatchers.Default) {
        HashingSource.sha256(FileSystem.SYSTEM.source(file)).use { source ->
            val buffer = Buffer()
            while (source.read(buffer, 65536) != -1L) {
                ensureActive()
                buffer.clear()
            }
            source.hash.hex()
        }
    }
}
