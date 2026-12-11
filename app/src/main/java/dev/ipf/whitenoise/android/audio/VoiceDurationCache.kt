package dev.ipf.whitenoise.android.audio

import android.util.LruCache
import java.io.File
import java.util.concurrent.atomic.AtomicLong

private const val DURATION_CACHE_MAX_ENTRIES = 256

/** Count-bounded LRU of probed voice clip durations with generation-gated cross-account invalidation. */
internal class VoiceDurationCache {
    private val entries = LruCache<String, Int>(DURATION_CACHE_MAX_ENTRIES)
    private val generation = AtomicLong(0L)

    fun get(path: String): Int? = entries.get(path)

    fun captureGeneration(): Long = generation.get()

    fun putIfCurrent(
        path: String,
        durationMs: Int,
        capturedGeneration: Long,
    ) {
        if (durationMs > 0 && generation.get() == capturedGeneration) entries.put(path, durationMs)
    }

    fun clear() {
        generation.incrementAndGet()
        entries.evictAll()
    }

    fun cachedForTest(file: File): Int? = entries.get(file.absolutePath)

    fun seedForTest(
        file: File,
        durationMs: Int,
    ) {
        if (durationMs > 0) entries.put(file.absolutePath, durationMs)
    }
}
