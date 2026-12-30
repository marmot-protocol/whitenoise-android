package dev.ipf.whitenoise.android.audio

/** Ten minutes of 16 kHz mono PCM16, enough for a slow recognizer to fall far behind a long recording. */
internal const val MAX_DICTATION_BUFFER_SECONDS = 600
internal const val PCM_BYTES_PER_SECOND = 32_000
internal const val MAX_DICTATION_BUFFER_BYTES = MAX_DICTATION_BUFFER_SECONDS * PCM_BYTES_PER_SECOND

/** Every recording can hold this much without asking, so a long one cannot starve a queued or parked one. */
private const val GUARANTEED_BYTES_PER_RECORDING = 90 * PCM_BYTES_PER_SECOND
private const val EXTRA_BYTES_PER_RECORDING = MAX_DICTATION_BUFFER_BYTES - GUARANTEED_BYTES_PER_RECORDING
private const val SHARED_HEAP_DIVISOR = 8L

/**
 * Bounds the PCM of all recordings together. Several can wait for recognition at the same time, and ten minutes
 * for each of them would not fit the app's heap. Audio above a recording's guaranteed part is borrowed here.
 */
internal class ConversationDictationAudioMemory(
    private val sharedBytes: Int,
) {
    private var borrowedBytes = 0

    /** Admits growth to [requestedBytes] or changes nothing when the shared part is used up. */
    @Synchronized
    fun reserve(
        heldBytes: Int,
        requestedBytes: Int,
    ): Boolean {
        val growth = borrowed(requestedBytes) - borrowed(heldBytes)
        if (borrowedBytes + growth > sharedBytes) return false
        borrowedBytes += growth
        return true
    }

    /** Returns what a recording no longer needs. Growth was already admitted by [reserve]. */
    @Synchronized
    fun release(
        heldBytes: Int,
        remainingBytes: Int,
    ) {
        borrowedBytes -= (borrowed(heldBytes) - borrowed(remainingBytes)).coerceAtLeast(0)
    }

    /** Bytes that count against the shared part. The guaranteed part of each recording is never refused. */
    private fun borrowed(bytes: Int): Int = (bytes - GUARANTEED_BYTES_PER_RECORDING).coerceAtLeast(0)

    companion object {
        /** One recording always reaches the full ten minutes; a large heap leaves room for a second one. */
        val shared =
            ConversationDictationAudioMemory(
                (Runtime.getRuntime().maxMemory() / SHARED_HEAP_DIVISOR)
                    .coerceIn(EXTRA_BYTES_PER_RECORDING.toLong(), 2L * EXTRA_BYTES_PER_RECORDING)
                    .toInt(),
            )
    }
}
