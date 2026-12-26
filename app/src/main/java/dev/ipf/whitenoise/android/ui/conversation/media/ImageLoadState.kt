package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.state.HostPerformanceAttemptSlot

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
) {
    /**
     * Whether the row shows a picture that should move, is not moving, and needs a tap to start, so Retry appears over
     * the picture. A photo whose sharper copy failed to load needs no button because the picture shown is complete.
     */
    val animationNeedsTap: Boolean
        get() = animationSource.keepsStill(presentation) && (failed || (animationSource.enabled && fileAwaitsTap))

    /** Whether the lookup finished with no file on this device and the row may not load the file by itself. */
    private val fileAwaitsTap: Boolean
        get() {
            val held = downloadActionReady && !startDownload
            return held && !cachedPlaintextOnEntry && !retainedPlaintextOnEntry
        }
}
