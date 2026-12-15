package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.common.LocalWindowFolds
import dev.ipf.whitenoise.android.ui.conversation.messages.editChromeAlpha
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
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
private const val EDIT_CHROME_FADE_END = 0.64f
private const val EDIT_WAKE_GLIDE_SHARE = 0.44f

/** Dismiss controls promptly, then keep widening through a slow keyboard wake without a dead interval. */
private val EditWakeEasing =
    Easing { fraction ->
        val early = (fraction * EDIT_IME_WAKE_TIMEOUT_MILLIS / EDIT_CHROME_DISMISS_MILLIS).coerceIn(0f, 1f)
        (1f - EDIT_WAKE_GLIDE_SHARE) * LinearOutSlowInEasing.transform(early) + EDIT_WAKE_GLIDE_SHARE * fraction
    }

/** Reads current window geometry across the menu's hand-back of the held inset. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberEditImeMetrics(
    heldImeBottom: (() -> Int)?,
    readTestMetrics: () -> EditImeMetrics?,
): () -> EditImeMetrics {
    val density = LocalDensity.current
    val imeInsets = WindowInsets.ime
    val imeTargetInsets = WindowInsets.imeAnimationTarget
    val navInsets = WindowInsets.navigationBars
    val usesImeProjection = LocalWindowFolds.current.tabletop == null
    val currentReadMetrics by rememberUpdatedState {
        readTestMetrics()
            ?: EditImeMetrics(
                imeBottomPx = imeInsets.getBottom(density),
                imeTargetBottomPx = imeTargetInsets.getBottom(density),
                navBottomPx = navInsets.getBottom(density),
                heldImeBottomPx = heldImeBottom?.invoke(),
                usesImeProjection = usesImeProjection,
            )
    }
    // Both the animation and graphics layer retain this reader as the menu hands padding back.
    return remember { { currentReadMetrics() } }
}

/** Live window-inset snapshot driving keyboard-coupled message-edit flight. */
internal data class EditImeMetrics(
    val imeBottomPx: Int,
    val imeTargetBottomPx: Int,
    val navBottomPx: Int,
    val heldImeBottomPx: Int?,
    val usesImeProjection: Boolean = true,
) {
    private val hasDockedTarget: Boolean
        get() = imeTargetBottomPx > navBottomPx

    /** Bypass the synchronized flight once both the keyboard and composer are at the docked height. */
    val alreadyDocked: Boolean
        get() =
            imeStartedRising &&
                projectionAligned &&
                (!hasDockedTarget || abs(imeBottomPx - imeTargetBottomPx) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX)

    /** A visible floating IME has neither a docked target nor a menu hold to restore. */
    val expectsDockedIme: Boolean
        get() = hasDockedTarget || (heldImeBottomPx ?: 0) > navBottomPx

    val wakeDetected: Boolean
        get() = hasDockedTarget || imeBottomPx > navBottomPx

    /** A still-closing IME can leave live inset values while the menu owns the composer height. */
    val imeStartedRising: Boolean
        get() = imeBottomPx > navBottomPx && (heldImeBottomPx == null || hasDockedTarget)

    /** A cold target can lead the IME. A held return still needs a live inset to distinguish a hide. */
    val canProjectFlight: Boolean
        get() = imeStartedRising || (heldImeBottomPx == null && usesImeProjection && hasDockedTarget)

    /** Whether the live composer is within a few pixels of the current keyboard target. */
    val projectionAligned: Boolean
        get() = abs(remainingLiftPx) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX

    /** Signed travel from the applied composer height to the keyboard's announced landing height. */
    val remainingLiftPx: Float
        get() = liftTo(imeTargetBottomPx)

    /** Measures the signed lift to a chosen [targetBottomPx] from the applied composer height. */
    fun liftTo(targetBottomPx: Int): Float {
        // In tabletop posture the composer uses a hinge-relative anchor.
        if (!usesImeProjection) return 0f
        // While the scaffold holds the keyboard height it consumes the live IME inset; only
        // the part of the navigation bar outside that inset still adds padding.
        val applied =
            heldImeBottomPx?.plus((navBottomPx - imeBottomPx).coerceAtLeast(0))
                ?: maxOf(navBottomPx, imeBottomPx)
        return (maxOf(navBottomPx, targetBottomPx, imeBottomPx) - applied).toFloat()
    }
}

/**
 * Snapshot-backed projection state for one edit flight. Projects the landing target to the settled
 * docked height while the soft keyboard rises so the bubble, text, and composer controls glide
 * straight into place.
 */
internal class EditFlightImeState(
    internal val imeCoupled: Boolean,
) {
    private var aligned by mutableStateOf(!imeCoupled)

    /** Remembers the target at wake for the rest of a held restore, including after the hold releases. */
    private var heldRestoreTargetPx by mutableStateOf<Int?>(null)
    private var followLiveEdge by mutableStateOf(false)
    private val liftWeight = Animatable(1f)

    /** Keeps a held restore's destination steady if the IME is retargeted mid-descent. */
    fun pinHeldRestoreTarget(metrics: EditImeMetrics) {
        heldRestoreTargetPx = metrics.heldImeBottomPx?.let { metrics.imeTargetBottomPx }
        followLiveEdge = metrics.usesImeProjection && metrics.heldImeBottomPx == null && metrics.wakeDetected
    }

    /** A held or already docked composer does not move with the live keyboard edge. */
    fun verticalProgress(
        source: Rect,
        projected: Rect,
        live: Rect,
        progress: Float,
    ): Float =
        if (imeCoupled && followLiveEdge) {
            editVerticalProgress(source, projected, live, progress)
        } else {
            progress
        }

    /** Checks whether the projected landing point has caught up with the live composer. */
    fun isProjectionAligned(ime: EditImeMetrics): Boolean = abs(projectedLiftPx(ime)) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX

    /** Projects from the current composer bounds toward the pinned or live keyboard target. */
    private fun projectedLiftPx(ime: EditImeMetrics): Float = ime.liftTo(heldRestoreTargetPx ?: ime.imeTargetBottomPx)

    /** Locks projection offset to zero once live composer bounds align with the settled keyboard. */
    fun lockAligned() {
        aligned = true
    }

    /** Eases any residual projection to zero when the keyboard or menu hand-back takes longer than the tail. */
    suspend fun releaseProjectionSmoothly(scale: Float) {
        if (!imeCoupled || aligned) return
        val deadline = scaledMillis(EDIT_PROJECTION_RELEASE_MILLIS.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
        withTimeoutOrNull(deadline) {
            liftWeight.animateTo(0f, tween(EDIT_PROJECTION_RELEASE_MILLIS, easing = FastOutSlowInEasing))
        }
    }

    /**
     * Signed lift applied to landing targets, weighted by any release in progress. Upward travel is
     * capped at [maxSafeLiftPx] so the target stays on screen.
     */
    fun effectiveLiftPx(
        metrics: EditImeMetrics,
        maxSafeLiftPx: Float,
    ): Float {
        if (!imeCoupled || aligned) return 0f
        val weighted = projectedLiftPx(metrics) * liftWeight.value.coerceIn(0f, 1f)
        return weighted.coerceAtMost(maxSafeLiftPx.coerceAtLeast(0f))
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
 * 2. When a soft keyboard is expected to rise, holds the vertical glide until
 *    [EditImeMetrics.canProjectFlight] fires (bounded by the wake timeout), then drives the bubble,
 *    text morph, remaining backdrop clear, and composer pill reveal on a fixed
 *    `tween(EDIT_IME_SYNC_FLIGHT_MILLIS, LinearOutSlowInEasing)` curve sized to the platform IME
 *    animation (not frame-locked to it), projecting the target to the settled keyboard height and
 *    waiting in a bounded tail for final inset alignment. The held menu inset supplies the
 *    composer's laid-out height during restore.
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
    // Start both clocks together after the preview handoff. Each Animatable takes its start
    // time from the next frame; the decelerating chrome curve makes the lead-in visible on the frame after.
    coroutineScope {
        val leadMillis = if (imeState.imeCoupled) EDIT_IME_WAKE_TIMEOUT_MILLIS.toInt() else EDIT_CHROME_DISMISS_MILLIS
        val easing = if (imeState.imeCoupled) EditWakeEasing else LinearOutSlowInEasing
        val chromeDeadline = scaledMillis(leadMillis.toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS, scale)
        val chromeJob =
            launch {
                withTimeoutOrNull(chromeDeadline) {
                    chromeProgress.animateTo(1f, tween(leadMillis, easing = easing))
                }
            }
        try {
            if (!imeState.imeCoupled) {
                animateStandardFlight(progress, scaledBaseMillis)
            } else {
                val wakeTimeout = scaledMillis(EDIT_IME_WAKE_TIMEOUT_MILLIS, scale)
                val woke =
                    withTimeoutOrNull(wakeTimeout) {
                        snapshotFlow(readMetrics).first { it.canProjectFlight }
                    }
                // A cold keyboard can jump straight to its dock. Alignment stops projection,
                // but the new live edge must still constrain the bubble on this first frame.
                woke?.let(imeState::pinHeldRestoreTarget)
                if (woke == null || woke.alreadyDocked) {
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
    if (!imeState.isProjectionAligned(readMetrics())) {
        val tailBudget = scaledMillis(EDIT_IME_SETTLE_TAIL_MILLIS, scale)
        withTimeoutOrNull(tailBudget) {
            snapshotFlow(readMetrics).first {
                it.projectionAligned || !it.wakeDetected
            }
        }
    }
    if (!imeState.isProjectionAligned(readMetrics())) {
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
    val chromeAlpha = minOf((1f - chromeDismissProgress / EDIT_CHROME_FADE_END).coerceIn(0f, 1f), flightChrome)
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
