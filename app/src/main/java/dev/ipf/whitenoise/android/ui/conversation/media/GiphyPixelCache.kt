package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim

/**
 * Keeps recently decoded GIPHY pictures by address, within [maxBytes], so a returning tile or message needs no new
 * decode (#5949, #5953). Nothing recycles a picture it hands out: the pixels are freed once nobody refers to them.
 */
internal class GiphyPixelCache<V : Any>(
    private val maxBytes: Long,
    byteCount: (V) -> Int,
) {
    private val entries = ByteSizeLruCache<String, V>(maxBytes, sizeOf = byteCount)
    private var clears = 0

    /** Changes with every [clear], so a decode that began before one cannot be stored after it. */
    @get:Synchronized
    val generation: Int get() = clears

    /** Returns the picture of [url] and marks it as recently used. */
    @Synchronized
    fun get(url: String): V? = entries.get(url)

    /** Stores [picture] unless the cache was cleared since [startedIn] was read. */
    @Synchronized
    fun put(
        url: String,
        picture: V,
        startedIn: Int,
    ) {
        if (startedIn == clears) entries.put(url, picture)
    }

    /** Lets go of the least recently used pictures until the share [trim] allows remains. */
    @Synchronized
    fun trim(trim: PresentationMemoryTrim) {
        entries.trimToSize(trim.targetBytes(maxBytes))
    }

    /** Lets go of every picture and refuses decodes that are still running. */
    @Synchronized
    fun clear() {
        clears++
        entries.trimToSize(0L)
    }
}
