package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.media.MediaThumbnail
import kotlinx.coroutines.Deferred
import java.util.concurrent.ConcurrentHashMap

/** Single-flight registry of in-flight L2 display-thumbnail warms keyed by `messageId#index`. */
internal class DisplayThumbnailWarmRegistry {
    /** Running warms keyed by attachment, so concurrent callers share one decode. */
    private val inFlight = ConcurrentHashMap<String, Deferred<MediaThumbnail?>>()

    /** The in-flight warm registered under [key], if any. */
    operator fun get(key: String): Deferred<MediaThumbnail?>? = inFlight[key]

    /** True while a warm is registered under [key]. */
    fun contains(key: String): Boolean = inFlight.containsKey(key)

    /** Registers [deferred] under [key]; false when another warm already owns the key. */
    fun putIfAbsent(
        key: String,
        deferred: Deferred<MediaThumbnail?>,
    ): Boolean = inFlight.putIfAbsent(key, deferred) == null

    /** Unregisters [deferred] from [key] only while it is still the registered entry. */
    fun remove(
        key: String,
        deferred: Deferred<MediaThumbnail?>,
    ) {
        inFlight.remove(key, deferred)
    }
}
