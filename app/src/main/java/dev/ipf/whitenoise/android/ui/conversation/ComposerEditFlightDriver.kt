package dev.ipf.whitenoise.android.ui.conversation

import android.content.res.Configuration
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.conversation.messages.editChromeAlpha
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

internal const val EDIT_SURFACE_ALIGN_TOLERANCE_PX = 2f
internal const val EDIT_IME_SYNC_FLIGHT_MILLIS = 230
internal const val EDIT_CHROME_DISMISS_MILLIS = 180
internal const val EDIT_LEAD_IN_BACKDROP_FRACTION = 0.25f
private const val EDIT_IME_WAKE_TIMEOUT_MILLIS = 750L
internal const val EDIT_IME_SETTLE_TAIL_MILLIS = 350L
private const val EDIT_PROJECTION_RELEASE_MILLIS = 110
private const val EDIT_MAX_SCALED_FLIGHT_MILLIS = 10_000L
private const val EDIT_CHROME_INITIAL_SCALE = 0.94f
private val EditChromePartingDistance = 10.dp

/** True when no keyboard rise will follow: a hardware keyboard, or a shown IME, including a floating one with no bottom inset. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun keyboardRiseNotExpected(): Boolean =
    LocalConfiguration.current.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO || WindowInsets.isImeVisible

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

    /** True once live IME insets begin rising above the navigation bar. */
    val imeStartedRising: Boolean
        get() = wakeDetected && maxOf(imeBottomPx, presentedImeBottomPx) > navBottomPx

    val remainingLiftPx: Float
        get() {
            val applied = maxOf(imeBottomPx, navBottomPx, presentedImeBottomPx)
            return (maxOf(imeTargetBottomPx, imeBottomPx) - applied).coerceAtLeast(0).toFloat()
        }
}

/**
 * Snapshot-backed projection state for one edit flight. Projects the landing target upward by the
 * remaining IME lift while the soft keyboard rises so the bubble, text, and composer controls glide
 * straight to the settled docked height without plunging to the closed bottom or dropping back.
 */
internal class EditFlightImeState(
    internal val imeCoupled: Boolean,
) {
    private var aligned by mutableStateOf(!imeCoupled)
    private val liftWeight = Animatable(1f)

    /** Locks projection offset to zero once live composer bounds align with the settled keyboard. */
    fun lockAligned() {
        aligned = true
    }

    /** Eases any residual projection lift to zero so a slow-IME tail timeout never snaps down in one frame. */
    suspend fun releaseProjectionSmoothly(scale: Float) {
        if (!imeCoupled || aligned) return
        val deadline = scaledMillis(EDIT_PROJECTION_RELEASE_MILLIS.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
        withTimeoutOrNull(deadline) {
            liftWeight.animateTo(0f, tween(EDIT_PROJECTION_RELEASE_MILLIS, easing = FastOutSlowInEasing))
        }
    }

    /**
     * Upward offset applied to landing targets this frame: the remaining keyboard lift, weighted by any
     * smooth release in progress and capped at [maxSafeLiftPx] so the target never leaves the screen.
     */
    fun effectiveLiftPx(
        metrics: EditImeMetrics,
        maxSafeLiftPx: Float,
    ): Float {
        if (!imeCoupled || aligned) return 0f
        val weighted = metrics.remainingLiftPx * liftWeight.value.coerceIn(0f, 1f)
        return weighted.coerceIn(0f, maxSafeLiftPx.coerceAtLeast(0f))
    }

    /** Alpha of the real composer pill, revealed during the late part of the flight [progress]. */
    fun composerSurfaceAlpha(progress: Float): Float {
        val elapsed = progress - EDIT_COMPOSER_REVEAL_START
        return (elapsed / EDIT_COMPOSER_REVEAL_SPAN).coerceIn(0f, 1f)
    }

    /** Alpha of the drawn bubble shell, faded out as the real composer pill takes over. */
    fun shellAlpha(progress: Float): Float {
        val elapsed = progress - EDIT_SHELL_FADE_START
        return 1f - (elapsed / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
    }
}

/**
 * Combines frame-0 chrome dismissal lead-in with flight progress so the scrim and backdrop blur
 * soften immediately on tap (avoiding a static freeze while a cold IME wakes) and finish clearing
 * monotonically with the bubble landing.
 */
internal fun editBackdropPresence(
    flightProgress: Float,
    chromeDismissProgress: Float,
): Float {
    val leadIn = 1f - chromeDismissProgress.coerceIn(0f, 1f) * EDIT_LEAD_IN_BACKDROP_FRACTION
    return (leadIn * (1f - flightProgress.coerceIn(0f, 1f))).coerceIn(0f, 1f)
}

/**
 * Runs the edit flight with immediate frame-0 feedback and keyboard-aligned landing:
 * 1. Immediately on frame 0, starts parting and fading the reaction rail and action menu
 *    ([chromeProgress]), softening the backdrop and widening the bubble toward the composer
 *    ([editHorizontalProgress]) so tapping Edit shows motion on the first frame.
 * 2. When a soft keyboard is expected to rise, holds the bubble's vertical descent until
 *    [EditImeMetrics.imeStartedRising] fires (bounded by the wake timeout), then drives the bubble,
 *    text morph, remaining backdrop clear, and composer pill reveal on a fixed
 *    `tween(EDIT_IME_SYNC_FLIGHT_MILLIS, LinearOutSlowInEasing)` curve sized to the platform IME
 *    animation (not frame-locked to it), projecting the target to the settled keyboard height and
 *    waiting in a bounded tail for final inset alignment.
 * 3. When the keyboard is already open, hardware-backed, instant-snapped, or does not rise within
 *    the wake window, runs one smooth [COMPOSER_EDIT_MOTION_MILLIS] wave directly to live bounds.
 */
internal suspend fun runUnifiedEditFlight(
    progress: Animatable<Float, AnimationVector1D>,
    chromeProgress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledBaseMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale <= 0f || scaledBaseMillis > EDIT_MAX_SCALED_FLIGHT_MILLIS) return
    // Start both clocks during the composition that mounts the overlay. Each Animatable takes its start
    // time from the next frame; the decelerating chrome curve makes the lead-in visible on the frame after.
    coroutineScope {
        val chromeDeadline =
            scaledMillis(EDIT_CHROME_DISMISS_MILLIS.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
        val chromeJob =
            launch {
                withTimeoutOrNull(chromeDeadline) {
                    chromeProgress.animateTo(1f, tween(EDIT_CHROME_DISMISS_MILLIS, easing = LinearOutSlowInEasing))
                }
            }
        try {
            if (!imeState.imeCoupled) {
                animateStandardFlight(progress, scaledBaseMillis)
            } else {
                val wakeTimeout = scaledMillis(EDIT_IME_WAKE_TIMEOUT_MILLIS, scale)
                val woke =
                    withTimeoutOrNull(wakeTimeout) {
                        snapshotFlow(readMetrics).first { it.imeStartedRising }
                    }
                if (woke == null || woke.remainingLiftPx <= EDIT_SURFACE_ALIGN_TOLERANCE_PX) {
                    imeState.lockAligned()
                    animateStandardFlight(progress, scaledBaseMillis)
                } else {
                    trackRisingImeSynchronized(progress, imeState, readMetrics, scale)
                }
            }
        } finally {
            chromeJob.cancel()
        }
    }
}

/** Runs one [COMPOSER_EDIT_MOTION_MILLIS] flight straight to live bounds when no keyboard rise is coupled. */
private suspend fun animateStandardFlight(
    progress: Animatable<Float, AnimationVector1D>,
    scaledBaseMillis: Double,
) {
    val deadline = ceil(scaledBaseMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    withTimeoutOrNull(deadline) {
        progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = FastOutSlowInEasing))
    }
}

/**
 * Runs the keyboard-coupled flight once the IME starts rising: a fixed-duration tween toward the
 * projected docked target, then a bounded wait for insets to settle, easing out any leftover
 * projection before locking alignment so a slow keyboard never causes a one-frame drop.
 */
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
    if (readMetrics().remainingLiftPx > EDIT_SURFACE_ALIGN_TOLERANCE_PX) {
        imeState.releaseProjectionSmoothly(scale)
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
    chromeDismissProgress: Float,
    flightProgress: Float,
) {
    val flightChrome = editChromeAlpha(1f, handedOff = true, handoffProgress = flightProgress)
    val chromeAlpha = minOf((1f - chromeDismissProgress).coerceIn(0f, 1f), flightChrome)
    if (chromeAlpha <= 0f) return
    val scale = EDIT_CHROME_INITIAL_SCALE + (1f - EDIT_CHROME_INITIAL_SCALE) * chromeAlpha
    val partingPx = (1f - chromeAlpha) * EditChromePartingDistance.toPx()
    drawChromeSnapshot(reactionChrome, chromeAlpha, scale, offsetY = -partingPx)
    drawChromeSnapshot(menuChrome, chromeAlpha, scale, offsetY = partingPx)
}

/** Draws one handed-off chrome layer at its recorded screen bounds with the given fade, scale and parting offset. */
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

/** Scales a duration by the motion duration scale, capped at the longest flight we allow. */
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

/**
 * Per-flight cache of landing rectangles. Remembers editor and viewport offsets relative to the
 * composer surface so targets stay stable while the composer layer itself is transformed.
 */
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

    /** Rebuilds the reusable shell path for [bounds] and returns its outline and path. */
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

    /** Resolves this frame's surface, editor and viewport targets, falling back to the last known ones. */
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

    /** Uses the live editor bounds when the surface is untransformed, else the remembered offset from the surface. */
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

    /** Uses the live viewport bounds when the surface is untransformed, else the remembered offset from the surface. */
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

    /** Caches whether source and destination layouts wrap identically, so one layout can be drawn throughout. */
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

/**
 * True while [flight]'s handoff scrim is visible. Derived, so the overlay recomposes only when the scrim
 * appears or finishes fading, not on every flight frame.
 */
@Composable
internal fun rememberEditFlightShielding(
    flight: ComposerEditFlight,
    progress: Animatable<Float, AnimationVector1D>,
    chromeProgress: Animatable<Float, AnimationVector1D>,
): Boolean {
    val shielding by remember(flight) {
        derivedStateOf {
            flight.scrimColor.alpha > 0f && editBackdropPresence(progress.value, chromeProgress.value) > 0f
        }
    }
    return shielding
}

/**
 * Consumes taps over the active edit scrim so rapid double-taps cannot fall through to transcript rows.
 * Attached only while [shielding]: Compose delivers a pointer to the topmost sibling it hits, so a handler
 * left on the full-screen overlay after the scrim fades would swallow taps during the keyboard settle tail.
 */
internal fun Modifier.editFlightTouchShield(
    key: Any,
    shielding: Boolean,
): Modifier =
    if (!shielding) {
        this
    } else {
        pointerInput(key) {
            awaitPointerEventScope {
                while (true) {
                    awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
        }
    }

/** Screen origin of these coordinates, falling back to window bounds when the screen position is not finite. */
internal fun LayoutCoordinates.canvasScreenOrigin(): Offset? =
    takeIf { it.isAttached }?.let { coords ->
        val screen = coords.positionOnScreen()
        if (screen.x.isFinite() && screen.y.isFinite()) screen else coords.boundsInWindow().topLeft
    }

/** Screen bounds of attached, non-empty coordinates; null otherwise. */
internal fun LayoutCoordinates.screenBounds(): Rect? =
    takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 }?.let { coords ->
        val origin = coords.canvasScreenOrigin()
        origin?.let { Rect(it, coords.size.toSize()) }
    }
