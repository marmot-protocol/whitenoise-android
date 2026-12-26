package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.state.ConversationController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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

/** Observes [giphyByteCache] mutations so mounted GIPHY rows notice evicted bytes even while queued behind a GIF. */
@Composable
internal fun rememberCachedGiphyBytes(
    identity: Any,
    url: String?,
    retryToken: Int,
    animationSource: InlineAnimationSource,
): ByteArray? {
    val cacheRevision by giphyByteCache.revisions.collectAsStateWithLifecycle()
    val cached = remember(url, retryToken, cacheRevision) { url?.let(giphyByteCache::get) }
    LaunchedEffect(identity, url, cached == null, animationSource.fileArrived, animationSource.playbackStarted) {
        val evictedBeforeStart = cached == null && animationSource.fileArrived && !animationSource.playbackStarted
        if (url != null && evictedBeforeStart) {
            animationSource.reportMissingFile()
        }
    }
    return cached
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
    if (shown == null) return failed
    if (!source.keepsStill(shown) || !source.motionAllowed) return false
    if (failed) return true
    if (!source.enabled) return false
    val held = !loadsByItself && (source.fileMissing || url?.let(giphyByteCache::get) == null)
    return held || source.lostAgain
}

/** True when a GIPHY row should fetch or decode its bytes on this effect pass. */
internal fun shouldStartGiphyLoad(
    shouldLoad: Boolean,
    presentation: DecodedAttachmentPresentation?,
    animationSource: InlineAnimationSource,
    failed: Boolean,
    tappedRetry: Boolean,
): Boolean =
    !animationSource.lostAgain &&
        (!failed || tappedRetry) &&
        shouldLoad &&
        (presentation == null || tappedRetry || (animationSource.fileMissing && !animationSource.fileArrived))

/** Fetches and decodes one GIPHY card presentation, returning null on non-cancellation failure. */
internal suspend fun fetchRemoteGiphyPresentation(
    controller: ConversationController,
    request: RemoteGiphyMedia.ImageRequest,
    mayDownload: () -> Boolean,
): DecodedAttachmentPresentation? =
    try {
        val decoded =
            giphyAcquisition.useBytes(controller, request, mayDownload = mayDownload) { bytes ->
                decodeOwnedGiphyPresentation(controller, request, bytes)
            }
        currentCoroutineContext().ensureActive()
        decoded
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (
        @Suppress("TooGenericExceptionCaught") _: Throwable,
    ) {
        null
    }

/** Wraps [giphyViewerLoader] so a successful full-screen viewer load clears stale Retry state on the card. */
internal fun giphyViewerLoaderClearingRetry(
    controller: ConversationController,
    request: RemoteGiphyMedia.ImageRequest,
    onLoaded: () -> Unit,
): suspend (Boolean) -> DecodedAttachmentPresentation? {
    val loader = giphyViewerLoader(controller, request)
    return { animate -> loader(animate)?.also { onLoaded() } }
}

/**
 * Clears a missing-file Retry over a retained GIPHY still when focus returns after bytes were freshly restored in the
 * cache (such as from the full-screen viewer), even while another GIF holds the inline animation slot.
 */
@Composable
@Suppress("LongParameterList")
internal fun clearGiphyRetryOnViewerReturnEffect(
    identity: Any,
    presentation: DecodedAttachmentPresentation?,
    animationSource: InlineAnimationSource,
    failedRevision: Int,
    url: String?,
    onRestored: () -> Unit,
) {
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var wasWindowFocused by remember(identity) { mutableStateOf(windowFocused) }
    LaunchedEffect(identity, windowFocused) {
        val returnedToWindow = windowFocused && !wasWindowFocused
        wasWindowFocused = windowFocused
        val needsClear = failedRevision >= 0 || animationSource.lostAgain
        val restored =
            returnedToWindow &&
                presentation != null &&
                animationSource.keepsStill(presentation) &&
                needsClear &&
                giphyByteCache.writeRevision > failedRevision &&
                url?.let(giphyByteCache::get) != null
        if (restored) onRestored()
    }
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
