package dev.ipf.whitenoise.android.audio

import android.util.LruCache
import dev.ipf.whitenoise.android.media.sandbox.AutomaticAvDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

private const val DURATION_CACHE_MAX_ENTRIES = 256

/** Count-bounded LRU of probed voice clip durations with generation-gated cross-account invalidation. */
internal class VoiceDurationCache {
    private val entries = LruCache<String, Int>(DURATION_CACHE_MAX_ENTRIES)
    private val generation = AtomicLong(0L)

    /** Returns the cached duration in milliseconds for [key], or null if absent. */
    fun get(key: String): Int? = entries.get(key)

    /** Removes any cached duration for [key], for example after invalidating corrupt local bytes. */
    fun remove(key: String) {
        entries.remove(key)
    }

    /**
     * Returns the cached duration for [key], or probes [file] off-main and caches positive results under [key].
     * The probe waits for its turn for as long as the caller is active.
     */
    suspend fun probeOrGet(
        file: File,
        key: String,
        domain: AutomaticAvDomain?,
    ): Int {
        get(key)?.let { return it }
        val captured = captureGeneration()
        val probed =
            withContext(Dispatchers.IO) {
                IsolatedMediaDecoder
                    .probe(file, 1, false, domain) { isActive }
                    ?.durationMs
                    ?.coerceAtMost(Int.MAX_VALUE.toLong())
                    ?.toInt() ?: 0
            }
        putIfCurrent(key, probed, captured)
        return probed
    }

    /** Captures the current invalidation generation before an off-main duration probe. */
    fun captureGeneration(): Long = generation.get()

    /** Stores [durationMs] for [key] only when positive and [capturedGeneration] is still current. */
    @Synchronized
    fun putIfCurrent(
        key: String,
        durationMs: Int,
        capturedGeneration: Long,
    ) {
        if (durationMs > 0 && generation.get() == capturedGeneration) entries.put(key, durationMs)
    }

    /** Returns [reported] (recording it when positive) or falls back to the cached clip duration. */
    fun resolveInitialDuration(
        key: String,
        reported: Int,
        capturedGeneration: Long,
    ): Int {
        if (reported > 0) {
            putIfCurrent(key, reported, capturedGeneration)
            return reported
        }
        return get(key) ?: 0
    }

    /** Advances the generation counter and evicts all cached clip durations. */
    @Synchronized
    fun clear() {
        generation.incrementAndGet()
        entries.evictAll()
    }

    /** Invalidates probes before removing durations derived from removed playback paths or matching logical keys. */
    @Synchronized
    fun forgetPaths(
        paths: Set<String>,
        matchesKey: (String) -> Boolean = { false },
    ) {
        generation.incrementAndGet()
        paths.forEach(entries::remove)
        entries
            .snapshot()
            .keys
            .filter(matchesKey)
            .forEach(entries::remove)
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

/** True when two optional playback sources identify the same account, conversation, and message. */
internal fun VoicePlaybackSource?.samePlaybackSource(other: VoicePlaybackSource?): Boolean =
    this?.let {
        other != null &&
            it.accountRef == other.accountRef &&
            it.groupIdHex == other.groupIdHex &&
            it.messageIdHex == other.messageIdHex
    } ?: (other == null)

/** Returns this player's reported duration when positive, otherwise keeps [fallbackMs]. */
internal fun VoicePlaybackPlayer.positiveDurationOr(fallbackMs: Int): Int {
    val reported = runCatching { duration }.getOrNull()
    return reported?.takeIf { it > 0 } ?: fallbackMs
}

/** Stops the removed active input and invalidates cached durations for both paths and logical duration keys. */
internal fun VoicePlaybackController.retireAttachmentPlayback(
    paths: Set<String>,
    account: String,
    messageIdsHex: Set<String>,
    attachmentIndex: Int?,
) {
    if (ephemeralHold.ownsAny(paths)) stop()
    durationCache.forgetPaths(paths) { key -> matchesVoiceDurationKey(key, account, messageIdsHex, attachmentIndex) }
}

/** Matches logical `#5832` duration keys (`$account:$message#$index...`) scoped to [account] and slot. */
private fun matchesVoiceDurationKey(
    key: String,
    account: String,
    messageIdsHex: Set<String>,
    attachmentIndex: Int?,
): Boolean {
    val prefix = "$account:"
    if (!key.startsWith(prefix)) return false
    if (attachmentIndex == null) return true
    val rest = key.substring(prefix.length)
    return messageIdsHex.any { messageId ->
        val slot = "$messageId#$attachmentIndex"
        rest.startsWith("$slot:", ignoreCase = true) || rest.startsWith("$slot#", ignoreCase = true)
    }
}
