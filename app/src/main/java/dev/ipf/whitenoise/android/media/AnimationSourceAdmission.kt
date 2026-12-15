package dev.ipf.whitenoise.android.media

// Android-free content admission for sources that could reach the native animated
// decoder. The JVM fuzz module compiles this file, AnimationSourceGif.kt,
// AnimationSourceWebp.kt and ImageContainerBytes.kt verbatim, so keep these
// sources free of Android APIs, pixel decoding and payload copies.

/** Largest accepted canvas edge for a native animation source. */
internal const val MAX_ANIMATION_SOURCE_EDGE_PX: Int = 4096

/** Largest accepted canvas area (4 Mi pixels) for a native animation source. */
internal const val MAX_ANIMATION_SOURCE_CANVAS_PIXELS: Long = 4L * 1024L * 1024L

/** Largest accepted frame count for a native animation source. */
internal const val MAX_ANIMATION_SOURCE_FRAMES: Int = 1000

/**
 * Provisional aggregate compositing budget (32 Mi pixels): canvas area times frame
 * count. Every frame is charged the whole canvas because a partial frame still
 * composites onto it. This is a work bound, not a peak-memory claim, and remains
 * pending ordinary-corpus and native qualification (docs/animation-source-admission.md).
 */
internal const val MAX_ANIMATION_SOURCE_WORK_PIXELS: Long = 32L * 1024L * 1024L

/**
 * Separate aggregate compositing budget (36 Mi pixels) for explicit single-pass fullscreen
 * playback of a received GIF attachment that exceeded [MAX_ANIMATION_SOURCE_WORK_PIXELS] (#5365).
 */
internal const val MAX_VIEWER_GIF_WORK_PIXELS: Long = 36L * 1024L * 1024L

/** Container families that may reach the native animated decoder. */
internal enum class AnimationSourceKind {
    Gif,
    Webp,
}

/** Why a recognized GIF or WebP source may reach neither native decoder. */
internal enum class AnimationSourceRefusal {
    /** The recognized container is truncated, inconsistent or structurally invalid. */
    Malformed,

    /** The canvas exceeds [MAX_ANIMATION_SOURCE_EDGE_PX] or [MAX_ANIMATION_SOURCE_CANVAS_PIXELS]. */
    CanvasLimit,

    /** The source declares more than [MAX_ANIMATION_SOURCE_FRAMES] frames. */
    FrameLimit,

    /** Canvas area times frame count exceeds [MAX_ANIMATION_SOURCE_WORK_PIXELS]. */
    WorkLimit,
}

/** Content-derived decision about which decoder, if any, may see a source. */
internal sealed interface AnimationSourceAdmission {
    /** Neither GIF nor animated WebP: a non-GIF/WebP signature or a fully walked still WebP. */
    data object NotAnimation : AnimationSourceAdmission

    /** A fully walked GIF or animated WebP inside every canvas, frame and work limit. */
    data class Admitted(
        val kind: AnimationSourceKind,
        val canvasWidth: Int,
        val canvasHeight: Int,
        val frameCount: Int,
    ) : AnimationSourceAdmission

    /** A recognized GIF/WebP source that no decoder may receive. */
    data class Refused(
        val reason: AnimationSourceRefusal,
    ) : AnimationSourceAdmission
}

/**
 * Classifies [bytes] from content alone, so an advertised MIME type can neither
 * enable nor bypass animation admission. Every recognized GIF or WebP is walked
 * completely; malformed recognized bytes are [AnimationSourceAdmission.Refused],
 * never [AnimationSourceAdmission.NotAnimation].
 */
internal fun admitAnimationSource(bytes: ByteArray): AnimationSourceAdmission =
    when {
        isGif(bytes) -> admitGifAnimationSource(bytes)
        isWebp(bytes) -> admitWebpAnimationSource(bytes)
        else -> AnimationSourceAdmission.NotAnimation
    }

/**
 * Explicit fullscreen playback admission for received GIF attachments under [MAX_VIEWER_GIF_WORK_PIXELS].
 * Walks the complete GIF through its trailer with all existing edge, canvas and frame-count limits;
 * non-GIF containers are never widened.
 */
internal fun admitViewerGifAnimationSource(bytes: ByteArray): AnimationSourceAdmission =
    if (isGif(bytes)) {
        admitGifAnimationSource(bytes, maxWorkPixels = MAX_VIEWER_GIF_WORK_PIXELS)
    } else {
        AnimationSourceAdmission.NotAnimation
    }

/** Pure classification for a received GIF that exceeded only the automatic preview work budget (#5365). */
internal sealed interface ViewerGifBudgetClassification {
    /** Not a GIF over the automatic work budget, or refused for a non-work-limit reason. */
    data object None : ViewerGifBudgetClassification

    /** Valid complete GIF between [MAX_ANIMATION_SOURCE_WORK_PIXELS] and [MAX_VIEWER_GIF_WORK_PIXELS]. */
    data class PlayableInViewer(
        val admission: AnimationSourceAdmission.Admitted,
    ) : ViewerGifBudgetClassification

    /** GIF that exceeds even [MAX_VIEWER_GIF_WORK_PIXELS]; viewer keeps Save available without Play. */
    data object ExceedsViewerBudget : ViewerGifBudgetClassification
}

/** Combined automatic and viewer-GIF admission produced from a single container walk (#5365). */
internal data class AttachmentAnimationAdmission(
    val automatic: AnimationSourceAdmission,
    val viewerGifBudget: ViewerGifBudgetClassification,
)

/**
 * Classifies [bytes] for both automatic preview admission and the explicit fullscreen viewer GIF budget
 * in a single container walk, so large GIFs are never scanned twice before decoding or Play (#5365).
 */
internal fun admitAttachmentAnimation(bytes: ByteArray): AttachmentAnimationAdmission {
    if (!isGif(bytes)) {
        return AttachmentAnimationAdmission(
            automatic = admitAnimationSource(bytes),
            viewerGifBudget = ViewerGifBudgetClassification.None,
        )
    }
    return when (val viewer = admitGifAnimationSource(bytes, maxWorkPixels = MAX_VIEWER_GIF_WORK_PIXELS)) {
        is AnimationSourceAdmission.Admitted -> {
            val workPixels =
                viewer.canvasWidth.toLong() * viewer.canvasHeight.toLong() * viewer.frameCount.toLong()
            if (workPixels <= MAX_ANIMATION_SOURCE_WORK_PIXELS) {
                AttachmentAnimationAdmission(viewer, ViewerGifBudgetClassification.None)
            } else {
                AttachmentAnimationAdmission(
                    automatic = AnimationSourceAdmission.Refused(AnimationSourceRefusal.WorkLimit),
                    viewerGifBudget = ViewerGifBudgetClassification.PlayableInViewer(viewer),
                )
            }
        }
        is AnimationSourceAdmission.Refused ->
            AttachmentAnimationAdmission(
                automatic = viewer,
                viewerGifBudget =
                    if (viewer.reason == AnimationSourceRefusal.WorkLimit) {
                        ViewerGifBudgetClassification.ExceedsViewerBudget
                    } else {
                        ViewerGifBudgetClassification.None
                    },
            )
        AnimationSourceAdmission.NotAnimation ->
            AttachmentAnimationAdmission(viewer, ViewerGifBudgetClassification.None)
    }
}

/** Classifies whether [bytes] is a received GIF over the automatic preview budget. */
internal fun classifyViewerGifBudget(
    bytes: ByteArray,
    automaticAdmission: AnimationSourceAdmission = admitAnimationSource(bytes),
): ViewerGifBudgetClassification {
    if (automaticAdmission != AnimationSourceAdmission.Refused(AnimationSourceRefusal.WorkLimit) || !isGif(bytes)) {
        return ViewerGifBudgetClassification.None
    }
    return when (val viewerAdmission = admitViewerGifAnimationSource(bytes)) {
        is AnimationSourceAdmission.Admitted -> ViewerGifBudgetClassification.PlayableInViewer(viewerAdmission)
        is AnimationSourceAdmission.Refused ->
            if (viewerAdmission.reason == AnimationSourceRefusal.WorkLimit) {
                ViewerGifBudgetClassification.ExceedsViewerBudget
            } else {
                ViewerGifBudgetClassification.None
            }
        AnimationSourceAdmission.NotAnimation -> ViewerGifBudgetClassification.None
    }
}

/** Shared refusal for structurally invalid recognized containers. */
internal val malformedAnimationSource: AnimationSourceAdmission =
    AnimationSourceAdmission.Refused(AnimationSourceRefusal.Malformed)

/** True when [length] bytes starting at [offset] lie inside [bytes]; overflow-safe. */
internal fun hasAnimationSourceRange(
    bytes: ByteArray,
    offset: Long,
    length: Long,
): Boolean = offset >= 0L && length >= 0L && offset <= bytes.size.toLong() - length

/** Charges each discovered frame the full canvas and stops the walk at the first exceeded limit. */
internal class AnimationSourceBudget(
    val canvasWidth: Int,
    val canvasHeight: Int,
    private val maxWorkPixels: Long = MAX_ANIMATION_SOURCE_WORK_PIXELS,
) {
    private val canvasPixels = canvasWidth.toLong() * canvasHeight.toLong()

    /** Non-null when the canvas itself is empty or exceeds a per-canvas limit. */
    val canvasRefusal: AnimationSourceRefusal? =
        when {
            canvasWidth <= 0 || canvasHeight <= 0 -> AnimationSourceRefusal.Malformed
            canvasWidth > MAX_ANIMATION_SOURCE_EDGE_PX ||
                canvasHeight > MAX_ANIMATION_SOURCE_EDGE_PX ||
                canvasPixels > MAX_ANIMATION_SOURCE_CANVAS_PIXELS -> AnimationSourceRefusal.CanvasLimit
            else -> null
        }

    /** Frames charged so far. */
    var frames: Int = 0
        private set

    /** Charges one more frame; returns the limit it exceeded, if any. */
    fun addFrame(): AnimationSourceRefusal? {
        frames++
        // canvasPixels <= 2^48 and frames <= MAX + 1, so the product cannot overflow a Long.
        return when {
            frames > MAX_ANIMATION_SOURCE_FRAMES -> AnimationSourceRefusal.FrameLimit
            canvasPixels * frames > maxWorkPixels -> AnimationSourceRefusal.WorkLimit
            else -> null
        }
    }

    /** The admission for a completely walked source of [kind]. */
    fun admitted(kind: AnimationSourceKind): AnimationSourceAdmission =
        AnimationSourceAdmission.Admitted(
            kind,
            canvasWidth,
            canvasHeight,
            frames,
        )
}
