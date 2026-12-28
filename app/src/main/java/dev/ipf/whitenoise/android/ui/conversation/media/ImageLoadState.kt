package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.media.MediaThumbnail
import dev.ipf.whitenoise.android.state.DisplayThumbnailRequest
import dev.ipf.whitenoise.android.state.HostPerformanceAttemptSlot
import dev.ipf.whitenoise.android.state.cachePersistedThumbnail
import dev.ipf.whitenoise.android.state.displayAttachmentNativeState
import dev.ipf.whitenoise.android.state.evictCachedAttachment
import dev.ipf.whitenoise.android.state.readDisplayThumbnail
import dev.ipf.whitenoise.android.state.removesDisplayThumbnail
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Decodes an image attachment preview for [target] at [requestedMaxEdgePx]. */
internal suspend fun decodeTargetImage(
    target: ImageLoadTarget,
    bytes: ByteArray,
    requestedMaxEdgePx: Int,
): DecodedAttachmentPresentation? =
    decodeBubbleAttachmentImage(
        bytes = bytes,
        mediaType = target.reference.mediaType,
        staticMaxEdgePx = requestedMaxEdgePx,
        domain = target.controller.mediaTrustDomain,
    )

/** Everything an image surface's layout reads from [rememberImageLoadState]. */
internal class ImageLoadState(
    val decodeRequest: ThumbnailDecodeRequest,
    val presentation: DecodedAttachmentPresentation?,
    val failed: Boolean,
    val storageFailed: Boolean,
    val tooLargeToPreview: Boolean,
    val transfer: TileTransfer,
    val startDownload: Boolean,
    val downloadActionReady: Boolean,
    val cachedPlaintextOnEntry: Boolean,
    val retainedPlaintextOnEntry: Boolean,
    val animationSource: InlineAnimationSource,
    val mediaApplyHostAttempt: HostPerformanceAttemptSlot,
    val markFailed: (Throwable?) -> Unit,
    /** Loads the file again for a tap by the reader, and takes a failure off the row while it does. */
    val loadForReader: () -> Unit,
    /** Shared media keeps explicit over-picture Retry recovery even when chat motion is turned off. */
    val allowStillRetryWithoutMotion: Boolean = false,
) {
    /**
     * Whether the row shows a picture that should move, is not moving, and needs a tap to start, so Retry appears over
     * the picture. A photo whose sharper copy failed to load needs no button because the picture shown is complete.
     */
    val animationNeedsTap: Boolean
        get() =
            !transfer.active &&
                animationSource.keepsStill(presentation) &&
                (
                    (failed && (animationSource.motionAllowed || allowStillRetryWithoutMotion)) ||
                        (
                            (animationSource.enabled || allowStillRetryWithoutMotion) &&
                                (fileAwaitsTap || animationSource.lostAgain)
                        )
                )

    /** Whether the lookup finished with no file on this device and the row may not load the file by itself. */
    private val fileAwaitsTap: Boolean
        get() {
            val held = downloadActionReady && !startDownload
            return held && !cachedPlaintextOnEntry && !retainedPlaintextOnEntry
        }
}

/** Tracks auto-reload and explicit Retry tap epochs so layout resizes cannot reuse an earlier tap after re-eviction. */
internal class GifReloadEpochs {
    private var handledAutoReload = 0
    private var readerTaps = 0
    private var handledReaderTaps = 0

    /**
     * Records the reader's tap when it starts a load, and that load uses it up. With [alreadyServed] an earlier tap
     * still loads the file or has loaded it, and the request only repeats that tap, for example because the transfer
     * reported its file. Counting it again would let a later resize download a lost file without a tap.
     */
    fun recordReaderTap(alreadyServed: Boolean) {
        if (!alreadyServed) readerTaps++
    }

    /** Consumes pending epochs for one load-effect pass and returns whether auto-reload/resize must be skipped. */
    fun shouldSkip(
        autoReloadEpoch: Int,
        failed: Boolean,
        source: InlineAnimationSource,
    ): Boolean {
        val autoReloadTriggered = autoReloadEpoch != handledAutoReload
        handledAutoReload = autoReloadEpoch
        val freshReaderTap = readerTaps != handledReaderTaps
        handledReaderTaps = readerTaps
        return skipGifAutoReload(autoReloadTriggered, failed, source, freshReaderTap)
    }
}

/** True when a missing-file signal or layout resize must stay tap-only instead of restarting downloads. */
internal fun skipGifAutoReload(
    autoReloadTriggered: Boolean,
    failed: Boolean,
    source: InlineAnimationSource,
    freshReaderTap: Boolean,
): Boolean = (autoReloadTriggered || !freshReaderTap) && (failed || source.lostAgain)

/** Forwards [target] to [persistedAttachmentDownloadEffect] without repeating target fields. */
@Composable
internal fun persistedTargetDownloadEffect(
    target: ImageLoadTarget,
    isReady: () -> Boolean,
    ensureMaterialization: () -> Unit,
) = persistedAttachmentDownloadEffect(
    messageIdHex = target.messageIdHex,
    attachmentIndex = target.attachmentIndex,
    sourceEpoch = target.reference.sourceEpoch,
    controller = target.controller,
    appState = target.appState,
    isReady = isReady,
    ensureMaterialization = ensureMaterialization,
)

/** Remembers the inline GIF playback source backed by local attachment bytes for [target]. */
@Composable
internal fun rememberAttachmentInlineAnimationSource(
    decodeKeys: List<Any>,
    target: ImageLoadTarget,
    mine: Boolean,
): InlineAnimationSource =
    rememberInlineAnimationSource(
        decodeKeys,
        target.appState,
        target.controller.boundAccountRef,
        target.controller.group.groupIdHex,
    ) {
        localAttachmentBytes(target.controller, target.messageIdHex, target.attachmentIndex, mine)
    }

/** Outcome of checking persisted static display-thumbnail storage for an image bubble. */
internal sealed interface PersistedDisplayThumbnailLookup {
    /** Native state retired the thumbnail; caller must await the original download. */
    data object Removed : PersistedDisplayThumbnailLookup

    /** Persisted bitmap was found and promoted into L1 cache. */
    data class Loaded(
        val thumbnail: MediaThumbnail,
    ) : PersistedDisplayThumbnailLookup

    /** No persisted thumbnail was found (or the request became stale while probing). */
    data object None : PersistedDisplayThumbnailLookup
}

/** Reads and caches a persisted display thumbnail, or evicts cached attachment bytes if native retired it. */
internal suspend fun readPersistedDisplayThumbnail(
    target: ImageLoadTarget,
    thumbnailRequest: DisplayThumbnailRequest,
    requestedMaxEdgePx: Int,
    loadCurrent: suspend () -> Boolean,
): PersistedDisplayThumbnailLookup {
    val nativeState = target.controller.displayAttachmentNativeState(target.messageIdHex, target.attachmentIndex)
    if (!loadCurrent()) return PersistedDisplayThumbnailLookup.None
    if (nativeState?.removesDisplayThumbnail() == true) {
        withContext(NonCancellable) {
            target.controller.evictCachedAttachment(target.messageIdHex, target.attachmentIndex)
        }
        return PersistedDisplayThumbnailLookup.Removed
    }
    val persisted = nativeState?.let { target.appState.readDisplayThumbnail(thumbnailRequest, requestedMaxEdgePx, it) }
    if (persisted != null) {
        target.controller.cachePersistedThumbnail(
            target.messageIdHex,
            target.attachmentIndex,
            persisted,
            thumbnailRequest,
        )
        return PersistedDisplayThumbnailLookup.Loaded(persisted)
    }
    return PersistedDisplayThumbnailLookup.None
}

/**
 * Clears a missing-file Retry over a retained GIF still once verified bytes return on this device (for example after
 * the full-screen viewer loads them), even while another GIF holds the single inline animation slot.
 */
@Composable
@Suppress("LongParameterList")
internal fun clearGifRetryOnViewerReturnEffect(
    target: ImageLoadTarget,
    mine: Boolean,
    presentation: DecodedAttachmentPresentation?,
    animationSource: InlineAnimationSource,
    failedRevision: Long,
    onRestored: () -> Unit,
) {
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val cacheRevision by target.appState.mediaCacheRevision.collectAsStateWithLifecycle()
    var wasWindowFocused by remember(*target.keys) { mutableStateOf(windowFocused) }
    LaunchedEffect(*target.keys, windowFocused, cacheRevision) {
        val returnedToWindow = windowFocused && !wasWindowFocused
        wasWindowFocused = windowFocused
        val cacheUpdatedAfterFailure = failedRevision >= 0L && cacheRevision != failedRevision
        val needsClear =
            presentation != null &&
                animationSource.keepsStill(presentation) &&
                (failedRevision >= 0L || animationSource.lostAgain)
        if (needsClear && (returnedToWindow || cacheUpdatedAfterFailure)) {
            val restored =
                runCatchingCancellable {
                    localAttachmentBytesOrNull(
                        target.controller,
                        target.messageIdHex,
                        target.attachmentIndex,
                        mine,
                    ) != null
                }.getOrDefault(false)
            if (restored) onRestored()
        }
    }
}
