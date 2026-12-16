@file:Suppress("MagicNumber") // Default renderer polling tolerance is expressed in microseconds.

package dev.ipf.whitenoise.android.media.sandbox

/** The bounded PCM device boundary also permits deterministic hardware-refusal fixtures. */
internal interface RawPcmSink : AutoCloseable {
    val sampleRate: Int
    val channels: Int

    /**
     * Returns the number of selected PCM bytes consumed; callers retain any unconsumed suffix for the next
     * attempt.
     */
    fun write(
        bytes: ByteArray,
        offset: Int,
    ): Int

    /** Default keeps already-consumed fixture sinks compatible; the real sink retains partial DSP output. */
    fun write(
        bytes: ByteArray,
        offset: Int,
        byteCount: Int,
    ): Int {
        require(offset >= 0 && byteCount >= 0 && offset <= bytes.size - byteCount)
        if (byteCount == bytes.size - offset) return write(bytes, offset)
        val selected = bytes.copyOfRange(offset, offset + byteCount)
        return write(selected, 0)
    }

    /**
     * Allows the sink to flush end-of-input and return a polling tolerance without accepting more source
     * bytes.
     */
    fun prepareForWait(endOfStream: Boolean = false): Long = 1000L

    /** Returns the source-timeline endpoint already buffered by this sink. */
    fun bufferedPositionUs(): Long = writtenPositionUs()

    /** Returns source media already consumed by the mixer for scheduling further PCM writes. */
    val mixerPositionUs: Long get() = positionUs()

    /** Resumes the existing sink; it must not replace the selected compressed source. */
    fun play()

    /** Suspends output while retaining the source position and previously accepted PCM. */
    fun pause()

    /** Requests a supported source playback rate without changing the selected audio format. */
    fun speed(value: Float)

    /** Applies a finite playback gain without changing source or frame ownership. */
    fun volume(value: Float)

    /** Reports whether all accepted source media has reached its terminal output boundary. */
    fun drained(): Boolean

    /** Returns the source-timeline endpoint accepted from the decoder, excluding device-only silence. */
    fun writtenPositionUs(): Long

    /**
     * Returns the last established source playback position, without requiring the caller to access audio
     * hardware.
     */
    fun positionUs(): Long
}

/** Streaming AudioTrack needs strictly more than speed times its platform minimum at speeds above1. */
internal object RawPcmCapacity {
    const val MIN_SPEED = 0.25f
    const val MAX_SPEED = 2f
    const val MAX_BUFFER_BYTES = 1024 * 1024

    /**
     * Sizes an interleaved PCM16 device buffer in bytes, aligned to complete frames.
     * It exceeds the maximum-speed platform minimum by one frame and holds at least a quarter second.
     * Throws when these requirements exceed the fixed allocation ceiling.
     */
    fun bytes(
        minimumBytes: Int,
        sampleRate: Int,
        channels: Int,
    ): Int {
        require(minimumBytes > 0 && sampleRate in 8_000..96_000 && channels in 1..2)
        val frameBytes = channels * Short.SIZE_BYTES
        val speedMinimum = kotlin.math.ceil(minimumBytes.toDouble() * MAX_SPEED).toLong() + frameBytes
        val required = maxOf(speedMinimum, sampleRate.toLong() * frameBytes / 4)
        val aligned = (required + frameBytes - 1) / frameBytes * frameBytes
        require(aligned <= MAX_BUFFER_BYTES) { "Raw audio buffer requirement exceeds the bounded capacity" }
        return aligned.toInt()
    }
}
