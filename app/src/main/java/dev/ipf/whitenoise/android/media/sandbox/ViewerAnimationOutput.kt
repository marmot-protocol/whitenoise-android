package dev.ipf.whitenoise.android.media.sandbox

import dev.ipf.whitenoise.android.media.AnimationSourceAdmission
import dev.ipf.whitenoise.android.media.AnimationSourceKind
import dev.ipf.whitenoise.android.media.MAX_ANIMATION_SOURCE_CANVAS_PIXELS
import dev.ipf.whitenoise.android.media.MAX_ANIMATION_SOURCE_EDGE_PX

/** Exact source-sized viewer output; preview sessions retain their existing edge budget. */
internal data class ViewerAnimationOutput private constructor(
    val width: Int,
    val height: Int,
    val singlePassGifBudget: Boolean = false,
) {
    init {
        require(width in 1..MAX_ANIMATION_SOURCE_EDGE_PX && height in 1..MAX_ANIMATION_SOURCE_EDGE_PX)
        require(width.toLong() * height <= MAX_ANIMATION_SOURCE_CANVAS_PIXELS)
    }

    val capacityBytes: Int = (width.toLong() * height * Int.SIZE_BYTES).toInt()

    /** Requires the worker frame canvas to match the output dimensions negotiated for this animation session. */
    fun matches(
        width: Int,
        height: Int,
    ): Boolean = this.width == width && this.height == height

    companion object {
        /** Admits a source-resolution animation canvas only within the independent edge and total-pixel budgets. */
        fun fromDimensions(
            width: Int,
            height: Int,
            singlePassGifBudget: Boolean = false,
        ): ViewerAnimationOutput? =
            if (width in 1..MAX_ANIMATION_SOURCE_EDGE_PX &&
                height in 1..MAX_ANIMATION_SOURCE_EDGE_PX &&
                width.toLong() * height <= MAX_ANIMATION_SOURCE_CANVAS_PIXELS
            ) {
                ViewerAnimationOutput(width, height, singlePassGifBudget)
            } else {
                null
            }

        /**
         * Preserves the original canvas dimensions from a positively admitted animation instead of a sampled
         * preview size.
         */
        fun fromAdmission(
            admission: AnimationSourceAdmission,
            singlePassGifBudget: Boolean = false,
        ): ViewerAnimationOutput? =
            (admission as? AnimationSourceAdmission.Admitted)
                ?.takeIf { !singlePassGifBudget || it.kind == AnimationSourceKind.Gif }
                ?.let { fromDimensions(it.canvasWidth, it.canvasHeight, singlePassGifBudget) }
    }
}

/** Enforces the session's negotiated canvas before allocating any frame from untrusted metadata. */
internal fun animationFrameByteCount(
    width: Int,
    height: Int,
    edge: Int,
    capacity: Int,
    viewerOutput: ViewerAnimationOutput?,
): Int? {
    val sourceValid = ViewerAnimationOutput.fromDimensions(width, height) != null
    val sessionValid =
        if (viewerOutput == null) {
            edge in 1..AnimationFrameProtocol.MAX_EDGE
        } else {
            viewerOutput.matches(width, height) && capacity == viewerOutput.capacityBytes
        }
    return if (sourceValid && sessionValid) MediaDecodePolicy.pixelBytes(width, height, edge, capacity) else null
}
