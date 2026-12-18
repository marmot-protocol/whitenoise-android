package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.graphics.Brush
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
import dev.ipf.whitenoise.android.ui.conversation.BubbleFrameHandoff
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.sqrt

private const val POPUP_FRAME_LIMIT = 2
private const val FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS = 180L
private const val FOCUSED_SIZE_MATCH_TOLERANCE_PX = 2f
private const val FOCUSED_COMPACT_TRAVEL_END = 0.90f
private const val FOCUSED_COMPACT_BLEND_START = FOCUSED_COMPACT_TRAVEL_END
private const val FOCUSED_COMPACT_FEATHER_SETTLE_START = 0.65f
private const val FOCUSED_COMPACT_FEATHER_ENTRY_END = 0.15f
private const val FOCUSED_COMPACT_FEATHER_MAX_RATIO = 0.45f
private const val FOCUSED_COMPACT_FEATHER_MID_ALPHA = 0.92f
private const val FOCUSED_COMPACT_FEATHER_MID_STOP = 0.55f
private val DefaultFocusedBubbleCornerRadius = 16.dp
private val FocusedCompactFeatherTravelHeight = 36.dp
private val FocusedCompactFeatherHandoffHeight = 48.dp

/** Bubble container paint kept opaque while a compacted text bubble morphs height. */
@Immutable
internal data class FocusedLiftContainerStyle(
    val fillColor: Color,
    val borderColor: Color = Color.Unspecified,
    val borderWidth: Dp = 1.dp,
    val cornerRadius: Dp = DefaultFocusedBubbleCornerRadius,
    val lockSourceWidth: Boolean = true,
    val lastLineDepth: () -> Float? = { null },
)

/** Matches the preview to the actual source drawing across the host and popup windows. */
@Stable
internal class FocusedMessageLift(
    val source: FocusedMessageSource?,
    val motionEnabled: Boolean,
    var containerStyle: FocusedLiftContainerStyle? = null,
) {
    var target by mutableStateOf<Rect?>(null)
    var ready by mutableStateOf(false)
        private set

    /** The activity may dim the transcript once the popup has drawn its first visible preview. */
    var backdropReady by mutableStateOf(false)
        private set

    val firstFrame = BubbleFrameHandoff()
    var motionStarted by mutableStateOf(false)
        private set
    private var origin by mutableStateOf<FocusedMessageSourceBounds?>(null)
    private var exit by mutableStateOf<FocusedLiftExit?>(null)

    /** Keep the chat at least as blurred and dim as the return frame still visible in the popup. */
    var returnBackdropPresence by mutableFloatStateOf(0f)
        private set

    var clearLandingPicture by mutableStateOf(false)
        private set

    /** The commands can fade on tap while the popup still owns the message picture. */
    val editControlsAlpha = Animatable(1f)

    /** Retire input once on tap. Only drawing should observe the later change in picture ownership. */
    var handoffStarted by mutableStateOf(false)
    var handedOff by mutableStateOf(false)
        private set
    private var landingPictureCleared by mutableStateOf(false)

    /** Hands the lifted bubble over to an overlay (e.g. edit flight) without returning it to the transcript. */
    fun handoffToOverlay() {
        handoffStarted = true
        handedOff = true
        source?.routeDrawingToOverlay(false)
    }

    /** Latch the entry point after the destination and IME settle, while the source is still visible. */
    fun present(hasPreview: Boolean = source != null) {
        if (ready) return
        origin = source?.takeIf { motionEnabled && it.canTravel }?.bounds()
        ready = true
        backdropReady = !hasPreview
        if (!motionEnabled) motionStarted = true
    }

    /** Starts the shared transition clock once the popup's first resting frame has committed. */
    suspend fun startMotionAfterFirstDraw(hardware: Boolean) {
        if (motionStarted) return
        if (hardware) {
            // A hardware window can skip a commit callback. Keep requesting frames so the
            // popup cannot stall at zero opacity when no other animation is running.
            var remaining = POPUP_FRAME_LIMIT
            while (!firstFrame.isReleased && remaining > 0) {
                withFrameNanos {}
                remaining--
            }
        } else {
            // Software hosts have no window commit callbacks.
            withFrameNanos {}
            withFrameNanos {}
        }
        motionStarted = true
    }

    /** Resolve a fresh landing point and start from the drawn frame, including interrupted entry. */
    fun dismiss(progress: Float) {
        val destination = target?.takeIf { canStartDismiss(progress) } ?: return
        val drawnSource = source?.takeIf { it.drawingWidth > 0 }
        val landing = drawnSource?.bounds()?.takeIf { !motionEnabled || origin != null }
        if (motionEnabled && landing != null) returnBackdropPresence = progress
        exit =
            FocusedLiftExit(
                start = frame(destination, progress),
                landing = landing,
                progress = progress,
            )
    }

    private fun canStartDismiss(progress: Float): Boolean {
        val active = ready && !handedOff
        return active && exit == null && progress > 0f
    }

    internal fun shouldSkipPreviewDraw(
        width: Float,
        height: Float,
    ): Boolean {
        val unready = handedOff || !ready
        return unready || width <= 0f || height <= 0f
    }

    /** Wait for the transcript and clear the popup picture before dismissal can move the row. */
    suspend fun awaitTranscriptDraw() {
        val transcript = source?.takeIf { !handedOff && exit?.landing != null } ?: return
        try {
            val liveBounds = transcript.bounds() ?: return
            val landing = transcript.prepareLanding(liveBounds)
            withTimeoutOrNull(FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS) {
                if (!awaitAlignedTranscriptDraw(transcript, landing)) return@withTimeoutOrNull
                // Once the row has drawn, let it follow any reflow while the popup clears its last picture.
                transcript.routeDrawingToOverlay(false)
                clearLandingPicture = true
                snapshotFlow { landingPictureCleared }.first { it }
                withFrameNanos {}
            }
        } finally {
            // A detached source or a missed landing draw must also clear the popup and its backdrop.
            if (!clearLandingPicture) {
                transcript.routeDrawingToOverlay(false)
                clearLandingPicture = true
            }
            returnBackdropPresence = 0f
        }
    }

    /** Wait a frame after the popup draws at the current bounds before offering the row back. */
    private suspend fun awaitAlignedTranscriptDraw(
        transcript: FocusedMessageSource,
        landing: FocusedMessageLanding,
    ): Boolean {
        while (transcript.awaitAttachedFrameUntil { landing.drawnBounds == landing.bounds }) {
            val drawn = landing.bounds
            withFrameNanos {}
            if (transcript.bounds() == null) break
            landing.present(drawn)
            returnBackdropPresence = 0f
            val sourceUpdated =
                transcript.awaitAttachedFrameUntil { transcript.drawnInTranscript || drawn != landing.bounds }
            withFrameNanos {}
            if (sourceUpdated && landing.canReveal(transcript.bounds()) && transcript.drawnInTranscript) return true
        }
        return false
    }

    /** A completed overlay draw lets the close callback change the surrounding layout. */
    fun onLandingPictureCleared() {
        landingPictureCleared = true
    }

    /**
     * The activity can reach zero while the popup still shows the previous bubble and rail.
     * Follow the picture just drawn, keeping the last nonzero value until the landing is presented.
     */
    fun onPreviewDrawn(
        frame: FocusedLiftFrame,
        presence: Float,
    ) {
        val returning = exit
        // Reduced motion and a fast clock can reach full presence before the popup draws.
        if (returning == null && frame.opacity > 0f) backdropReady = true
        if (motionEnabled && returning?.landing != null && presence > 0f) returnBackdropPresence = presence
        val ownsSource =
            if (returning != null) {
                returning.landing != null || presence > 0f
            } else {
                origin != null || !frame.showPreview || presence >= 1f
            }
        source?.routeDrawingToOverlay(ownsSource)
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

/** Layout coordinate detachment can happen without a snapshot state write. */
private suspend fun FocusedMessageSource.awaitAttachedFrameUntil(ready: () -> Boolean): Boolean {
    while (bounds() != null) {
        if (ready()) return true
        withFrameNanos {}
    }
    return false
}

/** Computes one opening frame: compact text travels inside one rounded shell, then blends at exact target size. */
private fun openingFrame(
    start: FocusedMessageSourceBounds,
    destination: Rect,
    progress: Float,
    isMedia: Boolean,
): FocusedLiftFrame {
    val compactingText = !isMedia && boundsSizeDiffers(start.full, destination)
    if (!compactingText || progress <= 0f || progress >= 1f) {
        val bounds = lerp(start.full, destination, progress)
        val clip = lerp(start.visible, destination, progress)
        return FocusedLiftFrame(
            bounds = bounds,
            clip = clip,
            showPreview = progress >= 1f,
            opacity = 1f,
            previewBlend = if (progress >= 1f) 1f else 0f,
        )
    }
    val travel = compactTravelCurve(progress)
    val bounds = lerp(start.full, destination, travel)
    val clip = lerp(start.visible, destination, travel)
    val previewBlend = focusedRamp(progress, FOCUSED_COMPACT_BLEND_START, 1f)
    val featherTravel =
        if (start.full.height - destination.height > FOCUSED_SIZE_MATCH_TOLERANCE_PX) travel else 0f
    return FocusedLiftFrame(
        bounds = bounds,
        clip = clip,
        showPreview = false,
        opacity = 1f,
        roundClip = true,
        previewBlend = previewBlend,
        compactTravel = featherTravel,
    )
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
            val compactingText = !isMedia && boundsSizeDiffers(end.full, start.bounds)
            val settledStart = remaining >= 1f && start.showPreview
            if (!compactingText || remaining <= 0f || settledStart) {
                val bounds = lerp(end.full, start.bounds, remaining)
                val clip = lerp(end.visible, start.clip, remaining)
                val showingPreview = start.showPreview && remaining >= 1f
                FocusedLiftFrame(
                    bounds = bounds,
                    clip = clip,
                    showPreview = showingPreview,
                    opacity = 1f,
                    previewBlend = if (showingPreview) 1f else 0f,
                )
            } else {
                val travel = compactTravelCurve(remaining)
                val bounds = lerp(end.full, start.bounds, travel)
                val clip = lerp(end.visible, start.clip, travel)
                val previewBlend =
                    start.previewBlend * focusedRamp(remaining, FOCUSED_COMPACT_BLEND_START, 1f)
                val featherTravel =
                    when {
                        end.full.height - start.bounds.height <= FOCUSED_SIZE_MATCH_TOLERANCE_PX -> 0f
                        start.roundClip -> start.compactTravel * travel
                        else -> travel
                    }
                FocusedLiftFrame(
                    bounds = bounds,
                    clip = clip,
                    showPreview = false,
                    opacity = 1f,
                    roundClip = true,
                    previewBlend = previewBlend,
                    compactTravel = featherTravel,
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
    val previewBlend: Float = if (showPreview) 1f else 0f,
    val compactTravel: Float = 0f,
)

/** Spreads tall-bubble height compaction across the full popup curve instead of slamming shut early. */
private fun compactTravelCurve(progress: Float): Float {
    val linear = (progress / FOCUSED_COMPACT_TRAVEL_END).coerceIn(0f, 1f)
    return linear * sqrt(linear)
}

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
        if (lift.shouldSkipPreviewDraw(size.width, size.height)) return@drawWithContent
        val progress = presence.value
        val source = lift.source
        val destination = lift.target ?: if (source == null) Rect(Offset.Zero, size) else return@drawWithContent
        val landing = source?.landing?.takeIf { progress <= 0f }
        val landingBounds = landing?.bounds
        val frame = lift.frame(destination, progress, landingBounds)
        drawFocusedPicture(source, destination, frame, lift.containerStyle)
        if (landing != null && landingBounds != null) landing.acknowledge(landingBounds)
        // The recorded drawing has now reached the popup. Keep the layout footprint but suppress its second copy.
        lift.onPreviewDrawn(frame, progress)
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
        this@drawCompactingRoundedBubble.drawLiftContent(source, bounds, frame, containerStyle)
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

/** Draws either the recorded transcript bubble, the compact preview, or a feathered handoff between them. */
private fun ContentDrawScope.drawLiftContent(
    source: FocusedMessageSource?,
    bounds: Rect,
    frame: FocusedLiftFrame,
    style: FocusedLiftContainerStyle? = null,
) {
    drawLiftLayer(bounds, frame.opacity) {
        val hasSource = source != null && source.drawingWidth > 0
        when {
            hasSource && !frame.showPreview && frame.previewBlend <= 0f -> {
                source.drawTravelPicture(this, bounds)
                drawCompactBottomFeather(bounds, frame.compactTravel, style)
            }
            hasSource && !frame.showPreview && frame.previewBlend < 1f -> {
                source.drawTravelPicture(this, bounds)
                drawCompactBottomFeather(bounds, frame.compactTravel, style)
                drawLiftLayer(bounds, frame.previewBlend) {
                    withTransform({ translate(bounds.left, bounds.top) }) {
                        this@drawLiftContent.drawContent()
                    }
                }
            }
            else -> {
                val scaleFactor = if (source?.isMedia == true && size.width > 0f) bounds.width / size.width else 1f
                withTransform({
                    translate(bounds.left, bounds.top)
                    if (scaleFactor != 1f) scale(scaleFactor, scaleFactor, Offset.Zero)
                }) { this@drawLiftContent.drawContent() }
            }
        }
    }
}

/**
 * Feathers the bottom edge of a compacting text bubble into the bubble fill so outgoing lines dissolve
 * softly instead of clipping mid-glyph and the source's bottom line clears before the ellipsized footer fades in.
 */
internal fun DrawScope.drawCompactBottomFeather(
    bounds: Rect,
    compactTravel: Float,
    style: FocusedLiftContainerStyle?,
) {
    if (style == null || !style.fillColor.isSpecified || compactTravel <= 0f) return
    val color = style.fillColor
    val baseHeightPx = FocusedCompactFeatherTravelHeight.toPx()
    val handoffHeightPx = FocusedCompactFeatherHandoffHeight.toPx()
    val handoffRamp = focusedRamp(compactTravel, FOCUSED_COMPACT_FEATHER_SETTLE_START, 1f)
    val entryRamp = (compactTravel / FOCUSED_COMPACT_FEATHER_ENTRY_END).coerceIn(0f, 1f)
    val featherHeight =
        ((baseHeightPx + (handoffHeightPx - baseHeightPx) * handoffRamp) * entryRamp)
            .coerceAtMost(bounds.height * FOCUSED_COMPACT_FEATHER_MAX_RATIO)
    // Finish covering the old line before the ellipsis appears. Leave all earlier lines intact.
    val depth = style.lastLineDepth()?.coerceIn(0f, bounds.height) ?: 0f
    val coverRamp = if (depth > 0f) handoffRamp else 0f
    val covered = depth * coverRamp
    val end = bounds.bottom - covered
    val top = (end - featherHeight * (1f - coverRamp * 0.9f)).coerceAtLeast(bounds.top)
    if (end <= top) {
        drawRect(color, bounds.topLeft, bounds.size)
        return
    }
    drawRect(
        brush =
            Brush.verticalGradient(
                0f to Color.Transparent,
                FOCUSED_COMPACT_FEATHER_MID_STOP to color.copy(alpha = FOCUSED_COMPACT_FEATHER_MID_ALPHA),
                1f to color,
                startY = top,
                endY = end,
            ),
        topLeft = Offset(bounds.left, top),
        size = Size(bounds.width, bounds.bottom - top),
    )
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
