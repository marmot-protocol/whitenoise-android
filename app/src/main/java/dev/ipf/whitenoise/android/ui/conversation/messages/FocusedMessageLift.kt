package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

private const val FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS = 180L
private const val FOCUSED_SIZE_MATCH_TOLERANCE_PX = 2f
private const val FOCUSED_FADE_OUT_START = 0.15f
private const val FOCUSED_HANDOFF_MID = 0.45f
private const val FOCUSED_FADE_IN_END = 0.85f
private const val FOCUSED_EXIT_FADE_OUT_END = 0.55f
private const val FOCUSED_EXIT_FADE_IN_START = 0.2f
private val DefaultFocusedBubbleCornerRadius = 16.dp

/** Bubble container paint kept opaque while a compacted text bubble morphs height. */
@Immutable
internal data class FocusedLiftContainerStyle(
    val fillColor: Color,
    val borderColor: Color = Color.Unspecified,
    val borderWidth: Dp = 1.dp,
    val cornerRadius: Dp = DefaultFocusedBubbleCornerRadius,
    val lockSourceWidth: Boolean = true,
)

/** Matches the preview to the actual source drawing across the host and popup windows. */
@Stable
internal class FocusedMessageLift(
    val source: FocusedMessageSource?,
    private val motionEnabled: Boolean,
    val containerStyle: FocusedLiftContainerStyle? = null,
) {
    var target by mutableStateOf<Rect?>(null)
    var ready by mutableStateOf(false)
        private set
    private var origin by mutableStateOf<FocusedMessageSourceBounds?>(null)
    private var exit by mutableStateOf<FocusedLiftExit?>(null)
    var clearLandingPicture by mutableStateOf(false)
        private set
    private var landingPictureCleared by mutableStateOf(false)

    /** Latch the entry point after the destination and IME settle, while the source is still visible. */
    fun present() {
        if (ready) return
        origin = source?.takeIf { motionEnabled && it.canTravel }?.bounds()
        ready = true
    }

    /** Resolve a fresh landing point and start from the drawn frame, including interrupted entry. */
    fun dismiss(progress: Float) {
        val destination = target ?: return
        if (!ready || exit != null || progress <= 0f) return
        val drawnSource = source?.takeIf { it.drawingWidth > 0 }
        exit =
            FocusedLiftExit(
                start = frame(destination, progress),
                landing = drawnSource?.bounds()?.takeIf { !motionEnabled || origin != null },
                progress = progress,
            )
    }

    /** Wait for the transcript and clear the popup picture before dismissal can move the row. */
    suspend fun awaitTranscriptDraw() {
        val transcript = source?.takeIf { exit?.landing != null } ?: return
        val liveBounds = transcript.bounds() ?: return
        val landing = transcript.prepareLanding(liveBounds)
        withTimeoutOrNull(FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS) {
            awaitAlignedTranscriptDraw(transcript, landing)
            // Once the row has drawn, let it follow any reflow while the popup clears its last picture.
            transcript.routeDrawingToOverlay(false)
            clearLandingPicture = true
            snapshotFlow { landingPictureCleared }.first { it }
            withFrameNanos {}
        }
        if (!clearLandingPicture) transcript.routeDrawingToOverlay(false)
    }

    /** Wait a frame after the popup draws at the current bounds before offering the row back. */
    private suspend fun awaitAlignedTranscriptDraw(
        transcript: FocusedMessageSource,
        landing: FocusedMessageLanding,
    ) {
        do {
            val drawn = snapshotFlow { landing.drawnBounds?.takeIf { it == landing.bounds } }.filterNotNull().first()
            withFrameNanos {}
            landing.present(drawn)
            snapshotFlow { transcript.drawnInTranscript || drawn != landing.bounds }.first { it }
            withFrameNanos {}
        } while (!landing.canReveal(transcript.bounds()) || !transcript.drawnInTranscript)
    }

    /** A completed overlay draw lets the close callback change the surrounding layout. */
    fun onLandingPictureCleared() {
        landingPictureCleared = true
    }

    /** Keep ownership through the aligned return, or until the bubble fades when the row is gone. */
    fun ownsSource(
        frame: FocusedLiftFrame,
        presence: Float,
    ): Boolean {
        val returning = exit
        if (returning != null) return returning.landing != null || presence > 0f
        return origin != null || !frame.showPreview || presence >= 1f
    }

    /** Drawable geometry and picture for one value of the overlay's shared transition clock. */
    fun frame(
        destination: Rect,
        progress: Float,
        liveLanding: FocusedMessageSourceBounds? = null,
    ): FocusedLiftFrame {
        val returning = exit
        val start = origin
        return when {
            returning != null -> {
                val currentLanding = liveLanding ?: returning.landing?.let { source?.bounds() }
                returning.frame(progress, currentLanding, isMedia = source?.isMedia == true)
            }
            start == null -> FocusedLiftFrame(destination, destination, showPreview = true, opacity = progress)
            else -> openingFrame(start, destination, progress, isMedia = source?.isMedia == true)
        }
    }
}

/** Computes one opening frame, using a rounded fade-through when compacting a non-media text bubble. */
private fun openingFrame(
    start: FocusedMessageSourceBounds,
    destination: Rect,
    progress: Float,
    isMedia: Boolean,
): FocusedLiftFrame {
    val bounds = lerp(start.full, destination, progress)
    val clip = lerp(start.visible, destination, progress)
    val compactingText = !isMedia && boundsSizeDiffers(start.full, destination)
    return if (!compactingText || progress <= 0f || progress >= 1f) {
        FocusedLiftFrame(bounds = bounds, clip = clip, showPreview = progress >= 1f, opacity = 1f)
    } else {
        val showPreview = progress >= FOCUSED_HANDOFF_MID
        val contentOpacity =
            if (showPreview) {
                focusedRamp(progress, FOCUSED_HANDOFF_MID, FOCUSED_FADE_IN_END)
            } else {
                1f - focusedRamp(progress, FOCUSED_FADE_OUT_START, FOCUSED_HANDOFF_MID)
            }
        FocusedLiftFrame(
            bounds = bounds,
            clip = clip,
            showPreview = showPreview,
            opacity = contentOpacity,
            roundClip = true,
        )
    }
}

private data class FocusedLiftExit(
    val start: FocusedLiftFrame,
    val landing: FocusedMessageSourceBounds?,
    val progress: Float,
) {
    /** A vanished source fades the current frame in place. A visible source gets the same drawing back. */
    fun frame(
        presence: Float,
        liveLanding: FocusedMessageSourceBounds?,
        isMedia: Boolean,
    ): FocusedLiftFrame {
        val remaining = (presence / progress).coerceIn(0f, 1f)
        val end = liveLanding ?: landing
        return if (end == null) {
            start.copy(opacity = start.opacity * remaining)
        } else {
            val bounds = lerp(end.full, start.bounds, remaining)
            val clip = lerp(end.visible, start.clip, remaining)
            val compactingText = !isMedia && boundsSizeDiffers(end.full, start.bounds)
            if (!compactingText || remaining <= 0f || remaining >= 1f) {
                FocusedLiftFrame(
                    bounds = bounds,
                    clip = clip,
                    showPreview = start.showPreview && remaining >= 1f,
                    opacity = 1f,
                )
            } else {
                val showPreview = start.showPreview && remaining >= FOCUSED_EXIT_FADE_OUT_END
                val contentOpacity =
                    if (showPreview) {
                        focusedRamp(remaining, FOCUSED_EXIT_FADE_OUT_END, FOCUSED_FADE_IN_END)
                    } else if (start.showPreview) {
                        1f - focusedRamp(remaining, FOCUSED_EXIT_FADE_IN_START, FOCUSED_EXIT_FADE_OUT_END)
                    } else {
                        1f
                    }
                FocusedLiftFrame(
                    bounds = bounds,
                    clip = clip,
                    showPreview = showPreview,
                    opacity = contentOpacity,
                    roundClip = true,
                )
            }
        }
    }
}

/** Screen-space picture and its visible portion, shared by the recording and compact preview. */
internal data class FocusedLiftFrame(
    val bounds: Rect,
    val clip: Rect,
    val showPreview: Boolean,
    val opacity: Float,
    val roundClip: Boolean = false,
)

private fun boundsSizeDiffers(
    first: Rect,
    second: Rect,
): Boolean =
    abs(first.width - second.width) > FOCUSED_SIZE_MATCH_TOLERANCE_PX ||
        abs(first.height - second.height) > FOCUSED_SIZE_MATCH_TOLERANCE_PX

private fun focusedRamp(
    value: Float,
    start: Float,
    end: Float,
): Float = ((value - start) / (end - start)).coerceIn(0f, 1f)

/** Draws one picture at a time so different text layouts cannot overlap during the lift. */
internal fun Modifier.focusedLiftPreview(
    lift: FocusedMessageLift,
    presence: State<Float>,
): Modifier =
    onGloballyPositioned {
        val screen = it.positionOnScreen()
        val hasSize = it.size.width > 0 && it.size.height > 0
        if (hasSize && screen.x.isFinite() && screen.y.isFinite()) {
            lift.target = Rect(screen, it.size.toSize())
        }
    }.drawWithContent {
        if (lift.clearLandingPicture) {
            lift.onLandingPictureCleared()
            return@drawWithContent
        }
        if (!lift.ready || size.width <= 0f || size.height <= 0f) return@drawWithContent
        val progress = presence.value
        val source = lift.source
        val destination = lift.target ?: if (source == null) Rect(Offset.Zero, size) else return@drawWithContent
        val landing = source?.landing?.takeIf { progress <= 0f }
        val landingBounds = landing?.bounds
        val frame = lift.frame(destination, progress, landingBounds)
        drawFocusedPicture(source, destination, frame, lift.containerStyle)
        if (landing != null && landingBounds != null) landing.acknowledge(landingBounds)
        // The recorded drawing has now reached the popup. Keep the layout footprint but suppress its second copy.
        if (source != null) {
            source.routeDrawingToOverlay(lift.ownsSource(frame, progress))
        }
    }

/** Draw the frame's chosen picture inside the part that was visible in the transcript. */
private fun ContentDrawScope.drawFocusedPicture(
    source: FocusedMessageSource?,
    destination: Rect,
    frame: FocusedLiftFrame,
    containerStyle: FocusedLiftContainerStyle?,
) {
    val bounds = frame.bounds.translate(-destination.topLeft)
    val clip = frame.clip.translate(-destination.topLeft)
    clipRect(clip.left, clip.top, clip.right, clip.bottom) {
        if (frame.roundClip) {
            this@drawFocusedPicture.drawCompactingRoundedBubble(source, bounds, frame, containerStyle)
        } else {
            this@drawFocusedPicture.drawLiftContent(source, bounds, frame)
        }
    }
}

/** Keeps the bubble's rounded silhouette and outline continuous while text compacts in height. */
private fun ContentDrawScope.drawCompactingRoundedBubble(
    source: FocusedMessageSource?,
    bounds: Rect,
    frame: FocusedLiftFrame,
    containerStyle: FocusedLiftContainerStyle?,
) {
    val radiusPx =
        (containerStyle?.cornerRadius ?: DefaultFocusedBubbleCornerRadius)
            .toPx()
            .coerceAtMost(minOf(bounds.width, bounds.height) / 2f)
    val corner = CornerRadius(radiusPx, radiusPx)
    val shapePath = Path().apply { addRoundRect(RoundRect(bounds, corner)) }
    if (containerStyle != null && containerStyle.fillColor.isSpecified) {
        drawPath(shapePath, containerStyle.fillColor)
    }
    clipPath(shapePath) {
        this@drawCompactingRoundedBubble.drawLiftContent(source, bounds, frame)
    }
    if (containerStyle != null && containerStyle.borderColor.isSpecified && containerStyle.borderWidth > 0.dp) {
        val strokePx = containerStyle.borderWidth.toPx()
        val inset = strokePx / 2f
        val insetRadius = (radiusPx - inset).coerceAtLeast(0f)
        drawRoundRect(
            color = containerStyle.borderColor,
            topLeft = Offset(bounds.left + inset, bounds.top + inset),
            size = Size((bounds.width - strokePx).coerceAtLeast(0f), (bounds.height - strokePx).coerceAtLeast(0f)),
            cornerRadius = CornerRadius(insetRadius, insetRadius),
            style = Stroke(width = strokePx),
        )
    }
}

/** Draws either the recorded transcript bubble or the live focused preview at its natural scale. */
private fun ContentDrawScope.drawLiftContent(
    source: FocusedMessageSource?,
    bounds: Rect,
    frame: FocusedLiftFrame,
) {
    drawLiftLayer(bounds, frame.opacity) {
        if (source != null && source.drawingWidth > 0 && !frame.showPreview) {
            source.drawTravelPicture(this, bounds)
        } else {
            val scaleFactor = if (source?.isMedia == true && size.width > 0f) bounds.width / size.width else 1f
            withTransform({
                translate(bounds.left, bounds.top)
                if (scaleFactor != 1f) scale(scaleFactor, scaleFactor, Offset.Zero)
            }) { this@drawLiftContent.drawContent() }
        }
    }
}

/** Groups fractional opacity so text and backgrounds fade together. */
private inline fun DrawScope.drawLiftLayer(
    bounds: Rect,
    alpha: Float,
    content: () -> Unit,
) {
    if (alpha <= 0f) return
    if (alpha >= 1f) {
        content()
        return
    }
    val canvas = drawContext.canvas
    canvas.saveLayer(bounds, Paint().apply { this.alpha = alpha })
    try {
        content()
    } finally {
        canvas.restore()
    }
}
