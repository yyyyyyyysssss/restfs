package io.restfs.sdk

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Pause stops new parts. Already submitted requests may still finish. */
class UploadTask internal constructor(
    private val client: RestFsClient, scope: CoroutineScope, source: UploadSource,
    options: UploadOptions, saved: UploadCheckpoint?
) {
    private val paused = MutableStateFlow(false)
    private val savedState = MutableStateFlow(saved)
    val checkpoint: UploadCheckpoint? get() = savedState.value

    val result: Deferred<FileMetadata> = scope.async {
        client.transfer(source, options.copy(onCheckpoint = {
            savedState.value = it
            options.onCheckpoint(it)
        }), saved) { paused.first { value -> !value } }
    }

    fun pause() { paused.value = true }
    fun resume() { paused.value = false }
    suspend fun cancel() {
        result.cancelAndJoin()
        if (result.isCancelled) checkpoint?.let { client.cancel(it) }
    }
}

fun RestFsClient.startUpload(
    scope: CoroutineScope, source: UploadSource, options: UploadOptions = UploadOptions(),
    checkpoint: UploadCheckpoint? = null
) = UploadTask(this, scope, source, options, checkpoint)
