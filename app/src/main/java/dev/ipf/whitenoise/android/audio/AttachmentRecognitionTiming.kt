package dev.ipf.whitenoise.android.audio

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

private const val RECOGNITION_OVERHEAD_MS = 5L * 60L * 1_000L
private const val FIRST_PIPE_WRITE_TIMEOUT_MS = 10_000L
private const val PIPE_STALL_TIMEOUT_MS = 90_000L
private const val PIPE_POLL_MS = 20L
private const val PIPE_WRITE_BYTES = 16_384

/** Bounds recognition using the duration from the isolated decoder. */
internal fun attachmentRecognitionTimeoutMs(durationUs: Long): Long {
    val maxDurationMs = MAX_PCM_DURATION_SECONDS * 1_000L
    val durationMs = if (durationUs > 0) (durationUs / 1_000L).coerceAtMost(maxDurationMs) else maxDurationMs
    // Allow another half of the duration for slower-than-real-time recognition.
    return RECOGNITION_OVERHEAD_MS + durationMs + durationMs / 2
}

/** Writes a PCM chunk through a nonblocking writer that returns zero on backpressure. */
internal suspend fun writeAttachmentPcm(
    byteCount: Int,
    started: Boolean,
    write: (offset: Int, count: Int) -> Int,
) {
    var offset = 0
    var stallTimeout = if (started) PIPE_STALL_TIMEOUT_MS else FIRST_PIPE_WRITE_TIMEOUT_MS
    while (offset < byteCount) {
        currentCoroutineContext().ensureActive()
        val count = minOf(PIPE_WRITE_BYTES, byteCount - offset)
        val written = write(offset, count)
        val progress =
            if (written > 0) {
                written
            } else {
                withTimeoutOrNull(stallTimeout) {
                    var retry: Int
                    do {
                        delay(PIPE_POLL_MS)
                        retry = write(offset, count)
                    } while (retry == 0)
                    retry
                } ?: throw AttachmentSpeechException(AttachmentSpeechFailure.TIMEOUT)
            }
        offset += progress
        // The recognizer can pause reads while it processes a full queued window.
        stallTimeout = PIPE_STALL_TIMEOUT_MS
    }
}
