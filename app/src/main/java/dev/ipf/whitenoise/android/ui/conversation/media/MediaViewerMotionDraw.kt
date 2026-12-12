package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
import kotlin.math.abs

private const val MEDIA_CONTENT_BLEND_START = 0.85f
private const val MEDIA_CONTENT_BLEND_INTERVAL = 0.15f
private const val MEDIA_ASPECT_MISMATCH_TOLERANCE = 0.02f

/** Keeps the still-image handoff within the same parent draw pass as the pager. */
internal class MediaViewerMotionDraw(
    private val hasVideoSurface: Boolean,
) {
    private val outline = Path()
    private val bodyOutline = Path()
    private val blendPaint = Paint()
    private var root: LayoutCoordinates? = null
    private var body: LayoutCoordinates? = null
    private var lastFrame: MediaMotionDrawGeometry? = null
    private var traveling = false
    private var retainingClose = false
    private var stillBodyBlend: StillBodyBlend? = null

    /** True while a close fallback still retains a live (unreleased) travel frame for video-alpha matching. */
    val hasRetainedCloseFrame: Boolean
        get() {
            val frame = lastFrame ?: return false
            return retainingClose && !frame.thumbnail.thumbnail.layer.isReleased
        }

    fun body(
        modifier: Modifier,
        videoAlpha: () -> Float,
    ): Modifier {
        val measured = modifier.onGloballyPositioned { body = it }
        return if (hasVideoSurface) {
            // The platform video surface needs a graphics-layer alpha.
            measured.graphicsLayer { alpha = videoAlpha() }
        } else {
            measured.drawWithContent {
                val blend = stillBodyBlend
                when {
                    !traveling -> drawContent()
                    blend != null -> drawStillBodyBlend(blend, bodyOutline) { drawContent() }
                }
            }
        }
    }

    fun travel(
        modifier: Modifier,
        knownAspect: Float?,
        thumbnail: () -> MediaViewerThumbnailRegistry.ResolvedThumbnail?,
        progress: () -> Float,
        retainLastOnClose: () -> Boolean = { false },
    ): Modifier =
        modifier
            .onGloballyPositioned { root = it }
            .drawWithContent {
                val retainClose = retainLastOnClose()
                val frame = geometry(progress(), knownAspect, thumbnail, retainClose)
                retainingClose = retainClose && frame != null
                val blendStill = !hasVideoSurface && frame != null && shouldBlendStillImage(frame)
                // Independently fading matching still-image crops can show both or neither; only cropped
                // aspect mismatches reveal the fitted viewer body behind the fading thumbnail near landing.
                traveling = !hasVideoSurface && frame != null
                stillBodyBlend = if (blendStill) frame.toStillBodyBlend(size) else null
                drawContent()
                if (frame != null) {
                    val activeBlend = if (hasVideoSurface || blendStill) blendPaint else null
                    drawMediaMotionThumbnail(frame, outline, activeBlend)
                }
            }

    /** Reads actual viewer coordinates only while its traveling copy can still paint. */
    private fun geometry(
        fraction: Float,
        knownAspect: Float?,
        thumbnail: () -> MediaViewerThumbnailRegistry.ResolvedThumbnail?,
        retainLast: Boolean,
    ): MediaMotionDrawGeometry? {
        if (fraction >= 1f || knownAspect == null) {
            lastFrame = null
            return null
        }
        val rootCoordinates = root?.takeIf { it.isAttached }
        val bodyCoordinates = body?.takeIf { it.isAttached }
        return if (rootCoordinates == null || bodyCoordinates == null) {
            null
        } else {
            val resolved =
                thumbnail()?.let { source ->
                    val origin = rootCoordinates.positionOnScreen()
                    MediaMotionDrawGeometry(
                        origin,
                        Rect(bodyCoordinates.positionOnScreen() - origin, bodyCoordinates.size.toSize()),
                        fraction,
                        knownAspect,
                        source,
                    )
                }
            if (resolved != null) {
                lastFrame = resolved
                resolved
            } else if (retainLast) {
                lastFrame?.takeIf { !it.thumbnail.thumbnail.layer.isReleased }?.copy(progress = fraction)
            } else {
                null
            }
        }
    }
}

/** Draws the measured crop. Only the video SurfaceView needs a composited opacity handoff. */
private fun DrawScope.drawMediaMotionThumbnail(
    frame: MediaMotionDrawGeometry,
    outline: Path,
    blendPaint: Paint?,
) {
    val current = frame.thumbnail
    val layer = current.thumbnail.layer
    val source = current.bounds.translate(-frame.origin)
    val bounds = mediaViewerMotionBounds(source, size, frame.progress, frame.aspectRatio, frame.viewport)
    outline.reset()
    val corners = current.corners
    val remaining = 1f - frame.progress
    outline.addRoundRect(
        RoundRect(
            bounds,
            CornerRadius(corners.topLeft * remaining),
            CornerRadius(corners.topRight * remaining),
            CornerRadius(corners.bottomRight * remaining),
            CornerRadius(corners.bottomLeft * remaining),
        ),
    )
    clipPath(outline) {
        val alpha = mediaViewerThumbnailBlendAlpha(frame.progress)
        val blend = blendPaint?.takeIf { alpha < 1f }
        if (blend != null) drawContext.canvas.saveLayer(bounds, blend.apply { this.alpha = alpha })
        try {
            val factor = mediaViewerThumbnailScale(layer.size.toSize(), bounds)
            translate(
                bounds.center.x - layer.size.width * factor / 2f,
                bounds.center.y - layer.size.height * factor / 2f,
            ) {
                scale(factor, factor, pivot = Offset.Zero) { drawLayer(layer) }
            }
        } finally {
            if (blend != null) drawContext.canvas.restore()
        }
    }
}

/** True when a cropped still thumbnail has entered the landing window and should crossfade to the fitted body. */
private fun shouldBlendStillImage(frame: MediaMotionDrawGeometry): Boolean {
    val layer = frame.thumbnail.thumbnail.layer
    return frame.progress >= MEDIA_CONTENT_BLEND_START &&
        mediaViewerAspectRatioDiffers(layer.size.toSize(), frame.aspectRatio)
}

/** Projects the live travel bounds and destination rect into viewport coordinates for the landing blend. */
private fun MediaMotionDrawGeometry.toStillBodyBlend(canvasSize: Size): StillBodyBlend {
    val source = thumbnail.bounds.translate(-origin)
    val bounds = mediaViewerMotionBounds(source, canvasSize, progress, aspectRatio, viewport)
    val destination = mediaViewerMotionBounds(source, canvasSize, 1f, aspectRatio, viewport)
    return StillBodyBlend(
        bounds = bounds.translate(-viewport.topLeft),
        destination = destination.translate(-viewport.topLeft),
        corners = thumbnail.corners,
        remaining = (1f - progress).coerceIn(0f, 1f),
    )
}

/** Projects the fitted viewer body into the live rounded travel rect so cropped tiles crossfade without snapping. */
private fun DrawScope.drawStillBodyBlend(
    blend: StillBodyBlend,
    outline: Path,
    drawBody: () -> Unit,
) {
    if (blend.destination.width <= 0f || blend.destination.height <= 0f) return
    val factor = maxOf(blend.bounds.width / blend.destination.width, blend.bounds.height / blend.destination.height)
    outline.reset()
    outline.addRoundRect(
        RoundRect(
            blend.bounds,
            CornerRadius(blend.corners.topLeft * blend.remaining),
            CornerRadius(blend.corners.topRight * blend.remaining),
            CornerRadius(blend.corners.bottomRight * blend.remaining),
            CornerRadius(blend.corners.bottomLeft * blend.remaining),
        ),
    )
    clipPath(outline) {
        translate(
            left = blend.bounds.center.x - blend.destination.center.x * factor,
            top = blend.bounds.center.y - blend.destination.center.y * factor,
        ) {
            scale(factor, factor, pivot = Offset.Zero) { drawBody() }
        }
    }
}

private data class StillBodyBlend(
    val bounds: Rect,
    val destination: Rect,
    val corners: MediaThumbnailCorners,
    val remaining: Float,
)

/** True when a cropped thumbnail's aspect ratio differs materially from the fitted destination. */
internal fun mediaViewerAspectRatioDiffers(
    thumbnail: Size,
    aspectRatio: Float,
): Boolean {
    val validThumbnail = thumbnail.width > 0f && thumbnail.height > 0f
    val validAspect = aspectRatio.isFinite() && aspectRatio > 0f
    if (!validThumbnail || !validAspect) return false
    val thumbnailAspect = thumbnail.width / thumbnail.height
    return abs(thumbnailAspect - aspectRatio) / maxOf(thumbnailAspect, aspectRatio) > MEDIA_ASPECT_MISMATCH_TOLERANCE
}

/** Alpha applied to the travelling thumbnail over the fitted viewer body during the landing blend. */
internal fun mediaViewerThumbnailBlendAlpha(progress: Float): Float {
    val remaining = 1f - progress
    return (remaining / MEDIA_CONTENT_BLEND_INTERVAL).coerceIn(0f, 1f)
}

private data class MediaMotionDrawGeometry(
    val origin: Offset,
    val viewport: Rect,
    val progress: Float,
    val aspectRatio: Float,
    val thumbnail: MediaViewerThumbnailRegistry.ResolvedThumbnail,
)

/** A settled or disabled canonical viewer never measures its source; active travel still checks live eligibility. */
internal fun mediaViewerContentAlpha(
    enabled: Boolean,
    progress: Float,
    sourceAvailable: () -> Boolean,
): Float =
    if (!enabled || progress >= 1f || !sourceAvailable()) {
        1f
    } else {
        ((progress - MEDIA_CONTENT_BLEND_START) / MEDIA_CONTENT_BLEND_INTERVAL).coerceIn(0f, 1f)
    }
