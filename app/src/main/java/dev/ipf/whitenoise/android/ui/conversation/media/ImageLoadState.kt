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
)
