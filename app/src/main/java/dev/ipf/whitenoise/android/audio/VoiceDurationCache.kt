package dev.ipf.whitenoise.android.audio

import android.util.LruCache
import java.io.File
import java.util.concurrent.atomic.AtomicLong

private const val DURATION_CACHE_MAX_ENTRIES = 256

/** Count-bounded LRU of probed voice clip durations with generation-gated cross-account invalidation. */
internal class VoiceDurationCache {
    private val entries = LruCache<String, Int>(DURATION_CACHE_MAX_ENTRIES)
    private val generation = AtomicLong(0L)

    /** Returns the cached duration in milliseconds for [path], or null if absent. */
    fun get(path: String): Int? = entries.get(path)

    /** Captures the current invalidation generation before an off-main duration probe. */
    fun captureGeneration(): Long = generation.get()

    /** Stores [durationMs] for [path] only when positive and [capturedGeneration] is still current. */
    fun putIfCurrent(
        path: String,
        durationMs: Int,
        capturedGeneration: Long,
    ) {
        if (durationMs > 0 && generation.get() == capturedGeneration) entries.put(path, durationMs)
    }

    /** Returns [reported] (recording it when positive) or falls back to the cached clip duration. */
    fun resolveInitialDuration(
        path: String,
        reported: Int,
        capturedGeneration: Long,
    ): Int {
        if (reported > 0) {
            putIfCurrent(path, reported, capturedGeneration)
            return reported
        }
        return get(path) ?: 0
    }

    /** Advances the generation counter and evicts all cached clip durations. */
    fun clear() {
        generation.incrementAndGet()
        entries.evictAll()
    }

    /** Returns the cached duration for [file] in tests, or null if absent. */
    fun cachedForTest(file: File): Int? = entries.get(file.absolutePath)

    /** Seeds a positive [durationMs] entry for [file] in tests. */
    fun seedForTest(
        file: File,
        durationMs: Int,
    ) {
        if (durationMs > 0) entries.put(file.absolutePath, durationMs)
    }
}

/** Returns this player's reported duration when positive, otherwise keeps [fallbackMs]. */
internal fun VoicePlaybackPlayer.positiveDurationOr(fallbackMs: Int): Int {
    val reported = runCatching { duration }.getOrNull()
    return reported?.takeIf { it > 0 } ?: fallbackMs
}
