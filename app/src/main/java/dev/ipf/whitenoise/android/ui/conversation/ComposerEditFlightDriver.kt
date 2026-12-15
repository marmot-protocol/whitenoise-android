package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.isImeVisible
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionOnScreen
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.unit.toSize
import dev.ipf.whitenoise.android.ui.common.LocalWindowFolds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil

internal const val EDIT_SURFACE_ALIGN_TOLERANCE_PX = 2f
internal const val EDIT_IME_SETTLE_TAIL_MILLIS = 350L

// Fail open for an unavailable software keyboard. A real inset ends this wait immediately.
internal const val EDIT_IME_START_BUDGET_MILLIS = 400L
private const val EDIT_DOCK_ADJUST_MILLIS = 96
private const val EDIT_PROJECTION_RELEASE_MILLIS = 110
private const val EDIT_MAX_SCALED_FLIGHT_MILLIS = 10_000L
private val EditGlide = CubicBezierEasing(0.25f, 0f, 0.35f, 1f)

/** Reads current window geometry across the menu's hand-back of the held inset. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun rememberEditImeMetrics(
    heldImeBottom: (() -> Int)?,
    readTestMetrics: () -> EditImeMetrics?,
): () -> EditImeMetrics {
    val density = LocalDensity.current
    val imeVisible = WindowInsets.isImeVisible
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
                imeVisible = imeVisible,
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
    val imeVisible: Boolean = false,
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

    /** Only project toward a dock reported by this window. A floating keyboard reserves no space. */
    val initialDockPx: Int
        get() =
            when {
                !usesImeProjection -> navBottomPx
                hasDockedTarget -> imeTargetBottomPx
                heldImeBottomPx != null -> heldImeBottomPx
                imeBottomPx > navBottomPx -> imeBottomPx
                else -> navBottomPx
            }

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
        // A held keyboard already includes the navigation strip, even while the live IME hides.
        val applied = maxOf(navBottomPx, heldImeBottomPx ?: imeBottomPx)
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
    internal val wakeTravelPx: Float = 0f,
) {
    var canvasCoordinates by mutableStateOf<LayoutCoordinates?>(null)
    val wakeLead = Animatable(0f)

    private var aligned by mutableStateOf(!imeCoupled)

    /** Retain the announced dock until the live inset settles or the projection eases away. */
    private var dockTargetPx by mutableStateOf<Int?>(null)
    private var followLiveEdge by mutableStateOf(false)
    private val liftWeight = Animatable(1f)

    private var initialDockPx by mutableStateOf<Int?>(null)
    private val toMeasuredDock = Animatable(0f)

    /** Start at the held or measured dock while the system prepares the input window. */
    fun prepare(metrics: EditImeMetrics) {
        initialDockPx = metrics.initialDockPx
        followLiveEdge = metrics.usesImeProjection && metrics.heldImeBottomPx == null
    }

    /** Morph only the residual difference when the actual keyboard reports a different height. */
    suspend fun measureDock(metrics: EditImeMetrics) {
        pinDockTarget(metrics)
        if (initialDockPx != dockTargetPx && metrics.remainingLiftPx > 0f) {
            toMeasuredDock.animateTo(1f, tween(EDIT_DOCK_ADJUST_MILLIS, easing = EditGlide))
        }
        initialDockPx = null
    }

    /** Back may clear the target before the keyboard starts moving down. Keep the current landing steady. */
    fun pinDockTarget(metrics: EditImeMetrics) {
        dockTargetPx = metrics.imeTargetBottomPx.takeIf { it > metrics.navBottomPx }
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
    fun isProjectionAligned(ime: EditImeMetrics): Boolean {
        val adapting = initialDockPx != null && dockTargetPx != null && initialDockPx != dockTargetPx
        return !adapting && abs(projectedLiftPx(ime)) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX
    }

    /** Projects from the current composer bounds toward the pinned or live keyboard target. */
    private fun projectedLiftPx(ime: EditImeMetrics): Float {
        val target = dockTargetPx ?: ime.imeTargetBottomPx
        // The menu still reserves the last measured keyboard. A transient shorter target
        // (e.g. before the suggestion strip attaches) must never push the editor below it.
        // MenuImeBackdrop already returns a genuinely shorter keyboard to its live edge.
        val measured = ime.liftTo(target).coerceAtLeast(0f)
        val initial = initialDockPx ?: return measured
        val fraction = toMeasuredDock.value
        return ime.liftTo(initial).coerceAtLeast(0f) * (1f - fraction) + measured * fraction
    }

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
     * Upward lift applied to landing targets, weighted by any release in progress. Upward travel is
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
}

/** Fade the traveling shell as the real composer takes over. */
internal fun editShellAlpha(progress: Float): Float {
    val elapsed = progress - EDIT_SHELL_FADE_START
    return 1f - (elapsed / EDIT_SHELL_FADE_INTERVAL).coerceIn(0f, 1f)
}

/** Clear the backdrop before the real editor, which is inside the blurred layer, becomes visible. */
internal fun editBackdropPresence(p: Float): Float = (1f - p / EDIT_COMPOSER_REVEAL_START).coerceIn(0f, 1f)

/**
 * While the activity submits its first picture, let Android announce the keyboard target.
 * One bounded window covers both a warm and cold show request. A physical keyboard or an
 * already visible IME needs only the picture. Never suspend the animation once it moves.
 */
internal suspend fun BubbleFrameHandoff.awaitEditStart(
    state: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
) = coroutineScope {
    val keyboard =
        launch(start = CoroutineStart.UNDISPATCHED) {
            if (state.imeCoupled) {
                withTimeoutOrNull(EDIT_IME_START_BUDGET_MILLIS) {
                    snapshotFlow(readMetrics).first { it.expectsDockedIme || it.imeVisible || !it.usesImeProjection }
                }
            }
        }
    awaitRelease()
    if (keyboard.isActive) {
        // The popup has handed us its picture. Move only while Android has yet to announce
        // a dock. Cancelling leaves the last drawn offset as the start of the same sweep.
        val lead =
            launch {
                state.wakeLead.animateTo(1f, tween(EDIT_IME_START_BUDGET_MILLIS.toInt(), easing = LinearEasing))
            }
        try {
            keyboard.join()
        } finally {
            lead.cancel()
        }
    }
}

/**
 * The popup and both axes share one short flight. Keyboard delivery can change the landing point,
 * but it cannot delay the start or trigger another flight. The editor takes input throughout settlement.
 */
internal suspend fun runUnifiedEditFlight(
    progress: Animatable<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledBaseMillis = COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale
    if (!scale.isFinite() || scale <= 0f || scaledBaseMillis > EDIT_MAX_SCALED_FLIGHT_MILLIS) return
    val deadline = ceil(scaledBaseMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    if (imeState.imeCoupled) imeState.prepare(readMetrics())
    coroutineScope {
        val keyboard =
            launch {
                if (imeState.imeCoupled) {
                    val metrics = snapshotFlow(readMetrics).first { it.imeTargetBottomPx > it.navBottomPx }
                    imeState.measureDock(metrics)
                }
            }
        try {
            withTimeoutOrNull(deadline) {
                progress.animateTo(1f, tween(COMPOSER_EDIT_MOTION_MILLIS, easing = EditGlide))
            }
            if (imeState.imeCoupled && !imeState.isProjectionAligned(readMetrics())) {
                withTimeoutOrNull(scaledMillis(EDIT_IME_SETTLE_TAIL_MILLIS, scale)) {
                    snapshotFlow { imeState.isProjectionAligned(readMetrics()) }.first { it }
                }
            }
        } finally {
            keyboard.cancel()
        }
    }
    if (!imeState.isProjectionAligned(readMetrics())) imeState.releaseProjectionSmoothly(scale)
    imeState.lockAligned()
    withFrameNanos {}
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
    private var surface: Rect? = null
    private var editorLocal: Rect? = null
    private var viewportLocal: Rect? = null
    val shellPath = Path()
    val borderPath = Path()
    private var cachedDestLayout: TextLayoutResult? = null
    private var cachedSameWrap = true
    private var lineExtent = 0f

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
    ): ResolvedEditTargets {
        val pill = sendMotion.sourceSurface
        val destSurface = surfaceAnchor?.screenBounds() ?: pill?.screenBounds() ?: surface ?: source.frameBoundsOnScreen
        surface = destSurface
        // Both children share the pill layer. Its translation and scale cancel in local coordinates.
        // Read through the last frame since wrapping, scroll and pill height can change after reveal.
        val viewport = pill.childBounds(editorViewport) ?: viewportLocal
        val editor = pill.childBounds(sendMotion.sourceEditor) ?: editorLocal
        viewportLocal = viewport
        editorLocal = editor
        val visible = viewport?.translate(destSurface.topLeft)
        val text = editor?.translate(destSurface.topLeft) ?: visible ?: destSurface
        return ResolvedEditTargets(destSurface, text, visible ?: text)
    }

    /** Ignore a child being detached or moved to another window during a composer replacement. */
    private fun LayoutCoordinates?.childBounds(child: LayoutCoordinates?): Rect? {
        val valid = child?.takeIf { it.isAttached && it.size.width > 0 && it.size.height > 0 }
        if (this?.isAttached != true || valid == null || findRootCoordinates() !== valid.findRootCoordinates()) {
            return null
        }
        val origin = localPositionOf(valid, Offset.Zero)
        return if (origin.x.isFinite() && origin.y.isFinite()) Rect(origin, valid.size.toSize()) else null
    }

    /** Measure the editor's longest line once per layout, relative to the moving text anchor. */
    fun reflowStart(
        source: ComposerEditSource,
        destination: TextLayoutResult?,
        editor: Rect,
        viewport: Rect,
    ): Float? {
        val rtl = source.paragraphDirection == ResolvedTextDirection.Rtl
        if (destination != null && destination !== cachedDestLayout) {
            cachedDestLayout = destination
            cachedSameWrap = sameLineWrapping(source.layout, destination)
            lineExtent = 0f
            if (!cachedSameWrap) {
                for (line in 0 until destination.lineCount) {
                    val extent =
                        if (rtl) {
                            destination.size.width - destination.getLineLeft(line)
                        } else {
                            destination.getLineRight(line)
                        }
                    lineExtent = maxOf(lineExtent, extent)
                }
            }
        }
        if (destination == null || cachedSameWrap) return null
        val bubble = source.frameBoundsOnScreen
        val text = source.textBoundsOnScreen
        return editReflowStart(
            if (rtl) text.right - bubble.left else bubble.right - text.left,
            if (rtl) editor.right - viewport.left else viewport.right - editor.left,
            lineExtent,
        )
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
