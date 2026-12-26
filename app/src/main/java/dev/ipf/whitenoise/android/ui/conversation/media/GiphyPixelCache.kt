package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.state.ConversationController

/** Room for the stills of about thirty GIF messages, so one that scrolls back needs no new decoder process (#5953). */
private const val GIPHY_STILL_CACHE_MAX_BYTES = 16L * 1024 * 1024

/** Decoded stills by address, each with whether its GIF is animated. */
internal val giphyStills =
    GiphyPixelCache<DecodedAttachmentPresentation.Static>(GIPHY_STILL_CACHE_MAX_BYTES) { it.bitmap.allocationByteCount }

/** Lets go of every decoded picture from GIF search when another account takes over. */
internal fun clearGiphyPictures() {
    giphyStills.clear()
    GiphyPreviewLoader.sharedPreviews.clear()
}

/** The still a returning row shows at once. Playback asks for the bytes again when they are gone. */
internal fun recentGiphyStill(
    controller: ConversationController,
    url: String?,
): DecodedAttachmentPresentation.Static? =
    url
        ?.takeIf { controller.ownsRetainedForegroundPresentation }
        ?.let(giphyStills::get)

/**
 * Whether the GIF at [url] needs a tap to load. This is true when its load [failed], or when [source] should animate
 * the [shown] picture but has no bytes on this device and the row does not load them automatically or will not do so
 * again. Paused motion needs no bytes.
 */
internal fun giphyNeedsTap(
    failed: Boolean,
    loadsByItself: Boolean,
    source: InlineAnimationSource,
    shown: DecodedAttachmentPresentation?,
    url: String?,
): Boolean {
    if (failed || !source.enabled || !source.keepsStill(shown)) return failed
    val held = !loadsByItself && (source.fileMissing || url?.let(giphyByteCache::get) == null)
    return held || source.lostAgain
}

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
