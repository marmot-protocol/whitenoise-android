package dev.ipf.whitenoise.android.audio

/** Ten minutes of 16 kHz mono PCM16, enough for a slow recognizer to fall far behind a long recording. */
internal const val MAX_DICTATION_BUFFER_SECONDS = 600
internal const val PCM_BYTES_PER_SECOND = 32_000
internal const val MAX_DICTATION_BUFFER_BYTES = MAX_DICTATION_BUFFER_SECONDS * PCM_BYTES_PER_SECOND

/** Every recording can hold this much without asking, so a long one cannot starve a queued or parked one. */
private const val GUARANTEED_BYTES_PER_RECORDING = 90 * PCM_BYTES_PER_SECOND
private const val EXTRA_BYTES_PER_RECORDING = MAX_DICTATION_BUFFER_BYTES - GUARANTEED_BYTES_PER_RECORDING
private const val SHARED_HEAP_DIVISOR = 8L

/** Joining or sealing segments copies them, so room for four must stay free when a recording grows. */
internal const val DICTATION_HEAP_RESERVE_BYTES =
    4L * CONTINUOUS_CALLER_AUDIO_SEGMENT_SECONDS * PCM_BYTES_PER_SECOND

/** What the app can still allocate before Android ends it for lack of memory. Uncollected garbage counts as used. */
private fun freeHeapBytes(): Long = with(Runtime.getRuntime()) { maxMemory() - (totalMemory() - freeMemory()) }

/**
 * Bounds the PCM of all recordings together. Several can wait for recognition at the same time, and ten minutes
 * for each of them would not fit the app's heap. Audio above a recording's guaranteed part is borrowed here, and only
 * while the rest of the app leaves enough of the heap free. A refusal ends the recording visibly with its audio kept.
 */
internal class ConversationDictationAudioMemory(
    private val sharedBytes: Int,
    private val freeHeap: () -> Long = ::freeHeapBytes,
    /** Runs with every small object that [describe] passes on. A test makes it fail as a full heap does. */
    private val describing: () -> Unit = {},
    /** Room for a copy of recorded audio. A test makes it fail as a full heap does. */
    val allocate: (Int) -> ByteArray = { ByteArray(it) },
) {
    private var borrowedBytes = 0

    /** Passes on a small object that recorded audio depends on, because the heap can refuse this one too. */
    fun <T> describe(made: T): T = made.also { describing() }

    /**
     * Admits growth to [requestedBytes] or changes nothing when the shared part or the free heap is used up.
     * [copyBytes] is what the recording allocates at once for this growth, which the free heap must hold as well.
     */
    @Synchronized
    fun reserve(
        heldBytes: Int,
        requestedBytes: Int,
        copyBytes: Int = 0,
    ): Boolean {
        val growth = borrowed(requestedBytes) - borrowed(heldBytes)
        if (borrowedBytes + growth > sharedBytes) return false
        if (growth > 0 && freeHeap() < growth + copyBytes + DICTATION_HEAP_RESERVE_BYTES) return false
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
