package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.conversation.messages.editChromeAlpha
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

internal const val EDIT_SURFACE_ALIGN_TOLERANCE_PX = 2f
internal const val EDIT_IME_SYNC_FLIGHT_MILLIS = 230
private const val EDIT_IME_WAKE_TIMEOUT_MILLIS = 750L
private const val EDIT_IME_SETTLE_TAIL_MILLIS = 280L
private const val EDIT_MAX_SCALED_FLIGHT_MILLIS = 10_000L
private const val EDIT_CHROME_INITIAL_SCALE = 0.94f
private val EditChromePartingDistance = 10.dp

/** Live window-inset snapshot driving keyboard-coupled message-edit flight. */
internal data class EditImeMetrics(
    val imeBottomPx: Int,
    val imeTargetBottomPx: Int,
    val navBottomPx: Int,
    val presentedImeBottomPx: Int,
) {
    val alreadyOpen: Boolean
        get() = imeBottomPx > navBottomPx || presentedImeBottomPx > navBottomPx

    val wakeDetected: Boolean
        get() = imeTargetBottomPx > navBottomPx || imeBottomPx > navBottomPx

    val totalLiftPx: Float
        get() = (maxOf(imeTargetBottomPx, imeBottomPx) - navBottomPx).coerceAtLeast(0).toFloat()

    val remainingLiftPx: Float
        get() {
            val applied = maxOf(imeBottomPx, navBottomPx, presentedImeBottomPx)
            return (maxOf(imeTargetBottomPx, imeBottomPx) - applied).coerceAtLeast(0).toFloat()
        }

    /** Normalized 0..1 keyboard rise progress above the navigation bar, 1:1 with the rising composer. */
    val liftFraction: Float
        get() {
            val total = totalLiftPx
            if (total <= 0f) return 1f
            val applied = maxOf(imeBottomPx, navBottomPx, presentedImeBottomPx)
            val current = (applied - navBottomPx).coerceAtLeast(0).toFloat()
            return (current / total).coerceIn(0f, 1f)
        }
}

/**
 * Snapshot-backed projection state for one edit flight. Projects the landing target upward by the
 * exact remaining IME lift so the bubble, text, scrim/blur, popup chrome, composer controls, and
 * soft keyboard all start and finish together on one shared 0..1 clock with zero drop-back.
 */
internal class EditFlightImeState(
    internal val imeCoupled: Boolean,
) {
    private var aligned by mutableStateOf(!imeCoupled)

    /** Locks projection offset to zero once live composer bounds align with the settled keyboard. */
    fun lockAligned() {
        aligned = true
    }

    fun effectiveLiftPx(
        metrics: EditImeMetrics,
        maxSafeLiftPx: Float,
    ): Float {
        if (!imeCoupled || aligned) return 0f
        return metrics.remainingLiftPx.coerceIn(0f, maxSafeLiftPx.coerceAtLeast(0f))
    }

    fun composerSurfaceAlpha(progress: Float): Float {
        val elapsed = progress - EDIT_COMPOSER_REVEAL_START
        return (elapsed / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
    }

    fun shellAlpha(progress: Float): Float {
        val elapsed = progress - EDIT_SHELL_FADE_START
        return 1f - (elapsed / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
    }
}

/**
 * Runs the single-clock synchronized edit flight:
 * 1. When a soft keyboard is expected to rise, waits at progress=0 (focused menu intact) until the
 *    keyboard actually starts rising above the navigation bar, then drives all five movements
 *    (menu dismissal, blur/scrim clearing, bubble+text morph, composer controls reveal, keyboard)
 *    1:1 with [EditImeMetrics.liftFraction] so they start and finish on the exact same frame.
 * 2. When the keyboard is already open, hardware-backed, instant-snapped, or does not rise within
 *    the wake window, runs one smooth [COMPOSER_EDIT_MOTION_MILLIS] wave directly to the live
 *    composer bounds with zero drop-back.
 */
internal suspend fun runUnifiedEditFlight(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledBaseMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale <= 0f || scaledBaseMillis > EDIT_MAX_SCALED_FLIGHT_MILLIS) return
    // Let frame 0 (handoff overlay + prefilled composer) commit before starting the flight clock.
    withFrameNanos {}
    if (!imeState.imeCoupled) {
        animateStandardFlight(progress, scaledBaseMillis)
    } else {
        val wakeTimeout = scaledMillis(EDIT_IME_WAKE_TIMEOUT_MILLIS, scale)
        val woke =
            withTimeoutOrNull(wakeTimeout) {
                snapshotFlow(readMetrics).first { it.wakeDetected && it.liftFraction > 0f }
            }
        if (woke == null || woke.remainingLiftPx <= EDIT_SURFACE_ALIGN_TOLERANCE_PX) {
            imeState.lockAligned()
            animateStandardFlight(progress, scaledBaseMillis)
        } else {
            trackRisingImeSynchronized(progress, imeState, readMetrics, scale)
        }
    }
}

private suspend fun animateStandardFlight(
    progress: Animatable<Float, AnimationVector1D>,
    scaledBaseMillis: Double,
) {
    val deadline = ceil(scaledBaseMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    withTimeoutOrNull(deadline) {
        progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = FastOutSlowInEasing))
    }
}

private suspend fun trackRisingImeSynchronized(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
    scale: Float,
) {
    // Run one smooth 60 fps deceleration curve matched to Android's native IME rise duration
    // while effectiveLiftPx keeps the docked composer target stationary underneath.
    val flightDeadline = scaledMillis(EDIT_IME_SYNC_FLIGHT_MILLIS.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
    withTimeoutOrNull(flightDeadline) {
        progress.animateTo(1f, tween(EDIT_IME_SYNC_FLIGHT_MILLIS, easing = LinearOutSlowInEasing))
    }
    if (readMetrics().remainingLiftPx > EDIT_SURFACE_ALIGN_TOLERANCE_PX) {
        val tailBudget = scaledMillis(EDIT_IME_SETTLE_TAIL_MILLIS, scale)
        withTimeoutOrNull(tailBudget) {
            snapshotFlow(readMetrics).first {
                it.remainingLiftPx <= EDIT_SURFACE_ALIGN_TOLERANCE_PX || !it.wakeDetected
            }
        }
    }
    imeState.lockAligned()
    // Present one aligned u=1.0 frame before clearing the overlay.
    withFrameNanos {}
}

/** Recorded reaction rail or action menu layer handed into the Activity window so popup teardown never stalls IME. */
internal data class EditChromeLayerSnapshot(
    val layer: GraphicsLayer,
    val boundsOnScreen: Rect,
)

/** Draws handed-off reaction rail and action menu behind the gliding bubble and rising keyboard. */
internal fun DrawScope.drawEditHandoffChrome(
    reactionChrome: EditChromeLayerSnapshot?,
    menuChrome: EditChromeLayerSnapshot?,
    progress: Float,
) {
    val chromeAlpha = editChromeAlpha(1f, handedOff = true, handoffProgress = progress)
    if (chromeAlpha <= 0f) return
    val scale = EDIT_CHROME_INITIAL_SCALE + (1f - EDIT_CHROME_INITIAL_SCALE) * chromeAlpha
    val partingPx = (1f - chromeAlpha) * EditChromePartingDistance.toPx()
    drawChromeSnapshot(reactionChrome, chromeAlpha, scale, offsetY = -partingPx)
    drawChromeSnapshot(menuChrome, chromeAlpha, scale, offsetY = partingPx)
}

private fun DrawScope.drawChromeSnapshot(
    snapshot: EditChromeLayerSnapshot?,
    alpha: Float,
    scale: Float,
    offsetY: Float,
) {
    val layer = snapshot?.layer?.takeUnless { it.isReleased } ?: return
    layer.alpha = alpha
    layer.scaleX = scale
    layer.scaleY = scale
    translate(snapshot.boundsOnScreen.left, snapshot.boundsOnScreen.top + offsetY) {
        drawLayer(layer)
    }
}

private fun scaledMillis(
    baseMillis: Long,
    scale: Float,
): Long = ceil(baseMillis.toDouble() * scale).toLong().coerceAtMost(EDIT_MAX_SCALED_FLIGHT_MILLIS)

/** Layer transform keeping the real composer pill aligned inside the morphing bubble as it reveals. */
internal data class ComposerEditSurfaceTransform(
    val alpha: Float,
    val translationX: Float,
    val translationY: Float,
    val scaleX: Float,
    val scaleY: Float,
) {
    companion object {
        val Identity = ComposerEditSurfaceTransform(1f, 0f, 0f, 1f, 1f)
    }
}

internal data class ResolvedEditTargets(
    val surface: Rect,
    val editor: Rect,
    val viewport: Rect,
)

internal class EditDestinationCache {
    var surface: Rect? = null
    var editor: Rect? = null
    var viewport: Rect? = null
    private var editorOffset: Offset? = null
    private var editorSize: Size? = null
    private var viewportOffset: Offset? = null
    private var viewportSize: Size? = null
    val shellPath = Path()
    val borderPath = Path()
    private var cachedDestLayout: TextLayoutResult? = null
    private var cachedSameWrap = true

    fun buildShell(
        bounds: Rect,
        topRadius: Float,
        bottomRadius: Float,
    ): Pair<RoundRect, Path> {
        val top = CornerRadius(topRadius)
        val bottom = CornerRadius(bottomRadius)
        val outline = RoundRect(bounds, top, top, bottom, bottom)
        shellPath.rewind()
        shellPath.addRoundRect(outline)
        return outline to shellPath
    }

    fun resolve(
        surfaceAnchor: LayoutCoordinates?,
        sendMotion: ComposerSendMotion,
        editorViewport: LayoutCoordinates?,
        source: ComposerEditSource,
        surfaceTransformed: Boolean,
    ): ResolvedEditTargets {
        val anchorBounds = surfaceAnchor?.screenBounds()
        val transformed = anchorBounds != null && surfaceTransformed
        val destSurface =
            anchorBounds ?: sendMotion.sourceSurface?.screenBounds() ?: surface ?: source.frameBoundsOnScreen
        val destEditor = resolveEditor(destSurface, sendMotion.sourceEditor?.screenBounds(), transformed)
        val destViewport = resolveViewport(destSurface, editorViewport?.screenBounds(), destEditor, transformed)
        surface = destSurface
        editor = destEditor
        viewport = destViewport
        return ResolvedEditTargets(destSurface, destEditor, destViewport)
    }

    private fun resolveEditor(
        destSurface: Rect,
        rawEditor: Rect?,
        surfaceTransformed: Boolean,
    ): Rect {
        if (!surfaceTransformed && rawEditor != null) {
            editorOffset = rawEditor.topLeft - destSurface.topLeft
            editorSize = rawEditor.size
            return rawEditor
        }
        val offset = editorOffset
        val size = editorSize
        return if (offset != null && size != null) {
            Rect(destSurface.topLeft + offset, size)
        } else {
            rawEditor ?: editor ?: destSurface
        }
    }

    private fun resolveViewport(
        destSurface: Rect,
        rawViewport: Rect?,
        fallbackEditor: Rect,
        surfaceTransformed: Boolean,
    ): Rect {
        if (!surfaceTransformed && rawViewport != null) {
            viewportOffset = rawViewport.topLeft - destSurface.topLeft
            viewportSize = rawViewport.size
            return rawViewport
        }
        val offset = viewportOffset
        val size = viewportSize
        return if (offset != null && size != null) {
            Rect(destSurface.topLeft + offset, size)
        } else {
            rawViewport ?: viewport ?: fallbackEditor
        }
    }

    fun matchesWrapping(
        source: TextLayoutResult,
        destination: TextLayoutResult?,
    ): Boolean {
        if (destination === cachedDestLayout) return cachedSameWrap
        cachedDestLayout = destination
        cachedSameWrap = sameLineWrapping(source, destination)
        return cachedSameWrap
    }
}

internal fun LayoutCoordinates.canvasScreenOrigin(): Offset? =
    takeIf { it.isAttached }?.let { coords ->
        val screen = coords.positionOnScreen()
        if (screen.x.isFinite() && screen.y.isFinite()) screen else coords.boundsInWindow().topLeft
    }

internal fun LayoutCoordinates.screenBounds(): Rect? =
    takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 }?.let { coords ->
        val origin = coords.canvasScreenOrigin()
        origin?.let { Rect(it, coords.size.toSize()) }
    }
