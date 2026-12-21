package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.sandbox.DecodedImage
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.ViewerSvgDecoder
import dev.ipf.whitenoise.android.media.sandbox.ViewerSvgRegion

/** Chat-only still presentation; public profile/event raster acquisition is deliberately unchanged. */
internal fun decodeChatAttachmentStill(
    bytes: ByteArray,
    maxEdgePx: Int,
): Bitmap? = decodeChatAttachmentStillWithInspection(bytes, maxEdgePx)?.bitmap

/**
 * Decodes a chat still image alongside validated original source metadata from the same worker IPC,
 * promoting the decoded pixels for display.
 */
internal fun decodeChatAttachmentStillWithInspection(
    bytes: ByteArray,
    maxEdgePx: Int,
): DecodedImage? {
    if (maxEdgePx <= 0 ||
        dev.ipf.whitenoise.android.media
            .admitAnimationSource(bytes) is dev.ipf.whitenoise.android.media.AnimationSourceAdmission.Refused
    ) {
        return null
    }
    val decoded =
        IsolatedMediaDecoder.decodeWithInspection(bytes, maxEdgePx, oriented = false)
            ?: decodeValidatedChatSvg(bytes, maxEdgePx)
    return decoded?.let { it.copy(bitmap = it.bitmap.let(DisplayBitmaps::toHardwareForDisplay)) }
}

/** Uses positively inspected original vector bytes for a chat preview instead of trusting its advertised MIME. */
private fun decodeValidatedChatSvg(
    bytes: ByteArray,
    maxEdgePx: Int,
): DecodedImage? =
    // A failed raster is not SVG admission: the permissionless parser must positively validate it.
    IsolatedMediaDecoder.svgInspect(bytes)?.let { info ->
        IsolatedMediaDecoder
            .svgRegion(
                bytes,
                ViewerSvgRegion(0.0, 0.0, info.width.toDouble(), info.height.toDouble()),
                maxEdgePx.coerceAtMost(ViewerSvgDecoder.MAX_VIEWPORT_EDGE),
            )?.let { bitmap -> DecodedImage(bitmap, info) }
    }
