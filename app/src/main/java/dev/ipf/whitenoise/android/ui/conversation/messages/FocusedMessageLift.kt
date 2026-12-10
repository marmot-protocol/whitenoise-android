package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.lerp
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

private const val FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS = 180L

/** Matches the preview to the actual source drawing across the host and popup windows. */
@Stable
internal class FocusedMessageLift(
    val source: FocusedMessageSource?,
    private val motionEnabled: Boolean,
) {
    var target by mutableStateOf<Rect?>(null)
    var ready by mutableStateOf(false)
        private set
    private var origin by mutableStateOf<FocusedMessageSourceBounds?>(null)
    private var exit by mutableStateOf<FocusedLiftExit?>(null)
    var clearLandingPicture by mutableStateOf(false)
        private set
    var handedOff by mutableStateOf(false)
        private set
    private var landingPictureCleared by mutableStateOf(false)

    /** Hands the lifted bubble over to an overlay (e.g. edit flight) without returning it to the transcript. */
    fun handoffToOverlay() {
        handedOff = true
        source?.routeDrawingToOverlay(false)
    }

    /** Latch the entry point after the destination and IME settle, while the source is still visible. */
    fun present() {
        if (ready) return
        origin = source?.takeIf { motionEnabled && it.canTravel }?.bounds()
        ready = true
    }

    /** Resolve a fresh landing point and start from the drawn frame, including interrupted entry. */
    fun dismiss(progress: Float) {
        val destination = target?.takeIf { canStartDismiss(progress) } ?: return
        val drawnSource = source?.takeIf { it.drawingWidth > 0 }
        exit =
            FocusedLiftExit(
                start = frame(destination, progress),
                landing = drawnSource?.bounds()?.takeIf { !motionEnabled || origin != null },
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
        return !frame.showPreview || presence >= 1f
    }

    /** Drawable geometry and picture for one value of the overlay's shared transition clock. */
    fun frame(
        destination: Rect,
        progress: Float,
        liveLanding: FocusedMessageSourceBounds? = null,
    ): FocusedLiftFrame {
        val returning = exit
        if (returning != null) {
            val currentLanding = liveLanding ?: returning.landing?.let { source?.bounds() }
            return returning.frame(progress, currentLanding)
        }
        val start = origin
        return if (start == null) {
            FocusedLiftFrame(destination, destination, showPreview = true, opacity = progress)
        } else {
            FocusedLiftFrame(
                bounds = lerp(start.full, destination, progress),
                clip = lerp(start.visible, destination, progress),
                showPreview = progress >= 1f,
                opacity = 1f,
            )
        }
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
    ): FocusedLiftFrame {
        val remaining = (presence / progress).coerceIn(0f, 1f)
        val end = liveLanding ?: landing ?: return start.copy(opacity = start.opacity * remaining)
        return FocusedLiftFrame(
            bounds = lerp(end.full, start.bounds, remaining),
            clip = lerp(end.visible, start.clip, remaining),
            showPreview = start.showPreview && remaining >= 1f,
            opacity = 1f,
        )
    }
}

/** Screen-space picture and its visible portion, shared by the recording and compact preview. */
internal data class FocusedLiftFrame(
    val bounds: Rect,
    val clip: Rect,
    val showPreview: Boolean,
    val opacity: Float,
)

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
        drawFocusedPicture(source, destination, frame)
        if (landing != null && landingBounds != null) landing.acknowledge(landingBounds)
        // The recorded drawing has now reached the popup. Keep the layout footprint but suppress its second copy.
        if (source != null) {
            source.routeDrawingToOverlay(lift.ownsSource(frame, progress))
        }
    }

/** Draw the frame’s chosen picture inside the part that was visible in the transcript. */
private fun ContentDrawScope.drawFocusedPicture(
    source: FocusedMessageSource?,
    destination: Rect,
    frame: FocusedLiftFrame,
) {
    val bounds = frame.bounds.translate(-destination.topLeft)
    val clip = frame.clip.translate(-destination.topLeft)
    clipRect(clip.left, clip.top, clip.right, clip.bottom) {
        drawLiftLayer(bounds, frame.opacity) {
            if (source != null && source.drawingWidth > 0 && !frame.showPreview) {
                source.drawTravelPicture(this, bounds)
            } else {
                withTransform({
                    translate(bounds.left, bounds.top)
                    val factor = bounds.width / size.width
                    scale(factor, factor, Offset.Zero)
                }) { this@drawFocusedPicture.drawContent() }
            }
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
