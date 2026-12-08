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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.unit.toSize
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

    /** Keep the aligned popup picture until the visible row has painted its own copy again. */
    suspend fun awaitTranscriptDraw() {
        val transcript = source ?: return
        if (exit?.landing == null || transcript.bounds() == null) return
        transcript.routeDrawingToOverlay(false)
        withTimeoutOrNull(FOCUSED_LANDING_DRAW_TIMEOUT_MILLIS) {
            snapshotFlow { transcript.drawnInTranscript }.first { it }
            withFrameNanos {}
        }
    }

    /** On the last return frame, the host and popup share the landing position again. */
    fun ownsSource(
        frame: FocusedLiftFrame,
        presence: Float,
    ): Boolean {
        if (exit != null) return presence > 0f
        return frame.previewAlpha < 1f || presence >= 1f
    }

    /** Drawable geometry and blend for one value of the overlay's shared transition clock. */
    fun frame(
        destination: Rect,
        progress: Float,
    ): FocusedLiftFrame {
        val returning = exit
        if (returning != null) return returning.frame(progress)
        val start = origin
        return if (start == null) {
            FocusedLiftFrame(destination, destination, 1f, progress)
        } else {
            FocusedLiftFrame(
                bounds = lerp(start.full, destination, progress),
                clip = lerp(start.visible, destination, progress),
                previewAlpha = previewBlend(progress),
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
    fun frame(presence: Float): FocusedLiftFrame {
        val remaining = (presence / progress).coerceIn(0f, 1f)
        val end = landing ?: return start.copy(opacity = start.opacity * remaining)
        return FocusedLiftFrame(
            bounds = lerp(end.full, start.bounds, remaining),
            clip = lerp(end.visible, start.clip, remaining),
            previewAlpha = previewBlend(presence),
            opacity = 1f,
        )
    }
}

/** Screen-space picture and its visible portion, shared by the recording and compact preview. */
internal data class FocusedLiftFrame(
    val bounds: Rect,
    val clip: Rect,
    val previewAlpha: Float,
    val opacity: Float,
)

private const val PREVIEW_BLEND_START = 0.45f

/** Let the selected bubble travel as itself before handing off to the bounded native preview. */
private fun previewBlend(progress: Float): Float {
    val fraction = (progress - PREVIEW_BLEND_START) / (1f - PREVIEW_BLEND_START)
    return fraction.coerceIn(0f, 1f)
}

/** Measures the untransformed preview, then draws both representations in the moving rectangle. */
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
        val destination = lift.target ?: return@drawWithContent
        if (!lift.ready || size.width <= 0f || size.height <= 0f) return@drawWithContent
        val frame = lift.frame(destination, presence.value)
        val bounds = frame.bounds.translate(-destination.topLeft)
        val clip = frame.clip.translate(-destination.topLeft)
        val source = lift.source
        val drawingWidth = source?.drawingWidth ?: 0
        clipRect(clip.left, clip.top, clip.right, clip.bottom) {
            if (source != null && drawingWidth > 0 && frame.previewAlpha < 1f) {
                drawLiftLayer(bounds, frame.opacity) {
                    withTransform({
                        translate(bounds.left, bounds.top)
                        val factor = bounds.width / drawingWidth
                        scale(factor, factor, Offset.Zero)
                    }) { source.drawPicture(this) }
                }
            }
            drawLiftLayer(bounds, frame.previewAlpha * frame.opacity) {
                withTransform({
                    translate(bounds.left, bounds.top)
                    val factor = bounds.width / size.width
                    scale(factor, factor, Offset.Zero)
                }) { this@drawWithContent.drawContent() }
            }
        }
        // The recorded drawing has now reached the popup. Keep the layout footprint but suppress its second copy.
        if (source != null) {
            source.routeDrawingToOverlay(lift.ownsSource(frame, presence.value))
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
