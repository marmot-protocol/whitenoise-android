package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateTo
import androidx.compose.animation.core.keyframes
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
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.ceil

internal const val COMPOSER_EDIT_MOTION_MILLIS = 144
internal const val EDIT_MOTION_DEADLINE_BUFFER_MILLIS = 320L
internal const val EDIT_TEXT_REFLOW_PROGRESS = 0.55f
internal const val EDIT_SURFACE_ALIGN_TOLERANCE_PX = 2f
internal const val EDIT_IME_SETTLE_TAIL_MILLIS = 350L

// Fail open for an unavailable software keyboard. A real inset ends this wait immediately.
internal const val EDIT_IME_START_BUDGET_MILLIS = 400L

// Keep clearing the backdrop and changing the surface tone until the cold keyboard reports.
internal const val EDIT_COLD_DOCK_LIMIT_MILLIS = 672L
private const val EDIT_FIRST_STEP = 0.025f
private const val EDIT_LEAD_END = 0.40f
private const val EDIT_COLD_LEAD_END = 0.42f
private val EditColdLead = CubicBezierEasing(0.09f, 0.44f, 0.42f, 0.82f)
private val EditLead = CubicBezierEasing(0.12f, 0.42f, 0.53f, 0.83f)

// The handoff is already underway when Android announces the keyboard height. Avoid a second slow
// start followed by a steep catch-up over the few frames available during the resize.
private val EditContinuingGlide = CubicBezierEasing(0.33f, 0.36f, 0.67f, 0.87f)
private const val EDIT_DOCK_ADJUST_MILLIS = 96
private const val EDIT_PROJECTION_RELEASE_MILLIS = 110
private const val EDIT_MAX_SCALED_FLIGHT_MILLIS = 10_000L
private val EditGlide = CubicBezierEasing(0.28f, 0.14f, 0.56f, 1f)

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

    /** The menu may reserve the old keyboard height long before the keyboard starts returning. */
    val destinationReady: Boolean
        get() = !usesImeProjection || hasDockedTarget || (heldImeBottomPx == null && (imeVisible || imeStartedRising))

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
        get() = liftTo(imeTargetBottomPx.toFloat())

    /** A held keyboard already includes the navigation strip, even while the live IME hides. */
    val composerInsetPx: Int
        get() = maxOf(navBottomPx, heldImeBottomPx ?: imeBottomPx)

    /** Measures the signed lift to a chosen [targetBottomPx] from the applied composer height. */
    fun liftTo(
        targetBottomPx: Float,
        appliedInsetPx: Int = composerInsetPx,
    ): Float {
        // In tabletop posture the composer uses a hinge-relative anchor.
        if (!usesImeProjection) return 0f
        return maxOf(navBottomPx.toFloat(), targetBottomPx, imeBottomPx.toFloat()) - appliedInsetPx
    }
}

/** Continue from the visible position if the keyboard announces a taller dock during the lead. */
private fun EditImeMetrics.heldLandingAt(
    held: Float?,
    progress: AnimationState<Float, AnimationVector1D>?,
): (() -> Float)? {
    if (heldImeBottomPx == null || held == null || progress == null) return null
    val start = progress.value
    val target = imeTargetBottomPx.toFloat()
    // The shell already multiplies lift by progress. Divide out that factor so the
    // remaining correction follows this flight, instead of racing a second tween.
    return if (target > held && start > 0f && start < 1f) {
        {
            val p = progress.value.coerceIn(start, 1f)
            held + (target - held) * (p - start) / ((1f - start) * p)
        }
    } else {
        null
    }
}

/** Both edges, text, corners and controls use this fraction so the bubble cannot inflate in place. */
internal fun EditFlightImeState.travelProgress(progress: Float): Float {
    val start = landingStartProgress ?: return 0f
    return ((progress - start) / (1f - start)).coerceIn(0f, 1f)
}

/** Keep the shell, text and controls on one path as Android changes the editor's live bounds. */
internal class EditFlightImeState(
    internal val imeCoupled: Boolean,
) {
    var canvasCoordinates by mutableStateOf<LayoutCoordinates?>(null)

    /** The palette and backdrop can change before either axis has a reliable destination. */
    var landingStartProgress by mutableStateOf<Float?>(0f)

    private var aligned by mutableStateOf(!imeCoupled)

    /** Retain the announced dock until the live inset settles or the projection eases away. */
    private var dockTargetPx by mutableStateOf<Int?>(null)
    private var drawnDockPx: Float? = null
    private var placedInsetPx by mutableStateOf<Int?>(null)
    private val liftWeight = Animatable(1f)

    private var initialDockPx by mutableStateOf<Float?>(null)
    private val toMeasuredDock = Animatable(0f)
    private var heldLanding: (() -> Float)? = null

    /** Start at the held or measured dock while the system prepares the input window. */
    fun prepare(metrics: EditImeMetrics) {
        // Preserve the menu height used by the first moving frame. A taller dock eases in from there.
        if (initialDockPx == null) initialDockPx = metrics.initialDockPx.toFloat()
    }

    /** Pair inset changes with the composer position that applied them. A detached composer has no placement. */
    fun updateComposerPlacement(metrics: EditImeMetrics?) {
        if (imeCoupled) placedInsetPx = metrics?.composerInsetPx
    }

    /** Morph only the residual difference when the actual keyboard reports a different height. */
    suspend fun measureDock(
        metrics: EditImeMetrics,
        progress: AnimationState<Float, AnimationVector1D>? = null,
    ) {
        // A retarget starts from the landing drawn now, even mid-adjustment, so it never jumps or doubles back.
        // A target change can arrive together with a lower live inset. Keep the prior frame's floor.
        val shown = dockTargetPx?.let { drawnDockPx ?: (projectedLiftPx(metrics) + appliedInset(metrics)) }
        heldLanding = if (shown == null) metrics.heldLandingAt(initialDockPx, progress) else null
        if (shown != null) {
            initialDockPx = shown
            toMeasuredDock.snapTo(0f)
        }
        pinDockTarget(metrics)
        val adjusting = initialDockPx != dockTargetPx?.toFloat() && (shown != null || metrics.remainingLiftPx > 0f)
        if (heldLanding == null && adjusting) {
            toMeasuredDock.animateTo(1f, tween(EDIT_DOCK_ADJUST_MILLIS, easing = EditGlide))
        }
        initialDockPx = null
    }

    /** Back may clear the target before the keyboard starts moving down. Keep the current landing steady. */
    fun pinDockTarget(metrics: EditImeMetrics) {
        dockTargetPx = metrics.imeTargetBottomPx.takeIf { it > metrics.navBottomPx }
    }

    private fun appliedInset(metrics: EditImeMetrics): Int = placedInsetPx ?: metrics.composerInsetPx

    /** Follow the known destination without letting a rising keyboard cover the moving message. */
    fun verticalProgress(
        source: Rect,
        projected: Rect,
        live: Rect,
        progress: Float,
        metrics: EditImeMetrics? = null,
    ): Float {
        val travel = travelProgress(progress)
        if (!imeCoupled || metrics?.usesImeProjection == false) return travel
        // A held composer reserves space before the keyboard appears. Placement can also lag a live resize.
        val gap = metrics?.let { appliedInset(it) - maxOf(it.imeBottomPx, it.navBottomPx) } ?: 0
        val edge = if (gap == 0) live else live.translate(0f, gap.toFloat())
        return editVerticalProgress(source, projected, edge, travel)
    }

    /** Checks whether the projected landing point has caught up with the live composer. */
    fun isProjectionAligned(ime: EditImeMetrics): Boolean {
        val adapting = initialDockPx != null && dockTargetPx != null && initialDockPx != dockTargetPx?.toFloat()
        return !adapting && abs(projectedLiftPx(ime)) <= EDIT_SURFACE_ALIGN_TOLERANCE_PX
    }

    /** Projects from the current composer bounds toward the pinned or live keyboard target. */
    private fun projectedLiftPx(ime: EditImeMetrics): Float {
        val target = heldLanding?.invoke() ?: (dockTargetPx ?: ime.imeTargetBottomPx).toFloat()
        val applied = appliedInset(ime)
        // The menu still reserves the last measured keyboard. A transient shorter target
        // (e.g. before the suggestion strip attaches) must never push the editor below it.
        // MenuImeBackdrop already returns a genuinely shorter keyboard to its live edge.
        val measured = ime.liftTo(target, applied).coerceAtLeast(0f)
        val initial = initialDockPx ?: return measured
        val fraction = toMeasuredDock.value
        return ime.liftTo(initial, applied).coerceAtLeast(0f) * (1f - fraction) + measured * fraction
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
        recordDraw: Boolean = false,
    ): Float {
        if (!imeCoupled || aligned) return 0f
        val weighted = projectedLiftPx(metrics) * liftWeight.value.coerceIn(0f, 1f)
        val lift = weighted.coerceAtMost(maxSafeLiftPx.coerceAtLeast(0f))
        // Popup and layer queries can precede the overlay draw. Only record a landing that was shown.
        if (recordDraw) drawnDockPx = appliedInset(metrics) + lift
        return lift
    }
}

/** Only a committed cold start can keep waiting beyond the popup handoff deadline. */
private suspend fun BubbleFrameHandoff.awaitEditDock(
    cold: Boolean,
    readMetrics: () -> EditImeMetrics,
) {
    val destination = snapshotFlow(readMetrics)
    val dock = withTimeoutOrNull(EDIT_IME_START_BUDGET_MILLIS) { destination.first { it.destinationReady } }
    if (dock == null && cold && isReleased) {
        withTimeoutOrNull(EDIT_COLD_DOCK_LIMIT_MILLIS - EDIT_IME_START_BUDGET_MILLIS) {
            destination.first { it.destinationReady }
        }
    }
}

/**
 * Wait for the replacement picture and allow a bounded time for Android to announce the dock.
 * A menu that reserved keyboard space already has a destination for both axes. With no reserved
 * space, soften the scrim and surface without guessing the direction of travel.
 */
internal suspend fun BubbleFrameHandoff.awaitEditStart(
    state: EditFlightImeState,
    progress: AnimationState<Float, AnimationVector1D>,
    readMetrics: () -> EditImeMetrics,
) = coroutineScope {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val canLead = scaledEditFlightDuration(scale) != null
    val cold = state.imeCoupled && canLead && readMetrics().heldImeBottomPx == null
    val keyboard =
        launch(start = CoroutineStart.UNDISPATCHED) {
            if (state.imeCoupled) awaitEditDock(cold, readMetrics)
        }
    withTimeoutOrNull(EDIT_IME_START_BUDGET_MILLIS) { awaitRelease() }
    if (!isReleased || !keyboard.isActive || !canLead) {
        keyboard.join()
        return@coroutineScope
    }
    val reserved = readMetrics().takeIf { (it.heldImeBottomPx ?: 0) > it.navBottomPx }
    if (reserved != null) state.prepare(reserved) else state.landingStartProgress = null
    val lead =
        launch(start = CoroutineStart.UNDISPATCHED) {
            // The wait budget is wall time. Leave enough distance for the measured landing.
            val budget = if (cold) EDIT_COLD_DOCK_LIMIT_MILLIS else EDIT_IME_START_BUDGET_MILLIS
            val leadMillis = (budget / scale).toInt().coerceAtLeast(1)
            progress.animateTo(
                if (cold) EDIT_COLD_LEAD_END else EDIT_LEAD_END,
                keyframes {
                    durationMillis = leadMillis
                    // The committed replacement already showed frame zero. Move a small step on
                    // the very next tick, even when a slow resize separates the first two ticks.
                    EDIT_FIRST_STEP at 0 using (if (cold) EditColdLead else EditLead)
                },
            )
        }
    keyboard.join()
    lead.cancelAndJoin()
    if (reserved == null) state.landingStartProgress = progress.value
}

/** The popup, text and shell share one short flight. The editor takes input throughout settlement. */
internal suspend fun runUnifiedEditFlight(
    progress: AnimationState<Float, AnimationVector1D>,
    imeState: EditFlightImeState,
    readMetrics: () -> EditImeMetrics,
): Boolean {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    val scaledBaseMillis = scaledEditFlightDuration(scale) ?: return false
    val deadline = ceil(scaledBaseMillis).toLong() + EDIT_MOTION_DEADLINE_BUFFER_MILLIS
    if (imeState.imeCoupled) imeState.prepare(readMetrics())
    val heldLead = progress.value > 0f && imeState.landingStartProgress == 0f
    val duration =
        if (heldLead) {
            (COMPOSER_EDIT_MOTION_MILLIS * (1f - progress.value)).toInt()
        } else {
            COMPOSER_EDIT_MOTION_MILLIS
        }
    val easing = if (progress.value > 0f) EditContinuingGlide else EditGlide
    coroutineScope {
        val keyboard =
            launch {
                if (imeState.imeCoupled) {
                    // An unheld keyboard can still change its docked height. A held restore keeps its first dock.
                    snapshotFlow(readMetrics)
                        .filter { it.imeTargetBottomPx > it.navBottomPx }
                        .transformWhile { metrics ->
                            emit(metrics)
                            metrics.heldImeBottomPx == null
                        }.distinctUntilChangedBy { it.imeTargetBottomPx }
                        .collectLatest { imeState.measureDock(it, progress) }
                }
            }
        try {
            withTimeoutOrNull(deadline) {
                // Continue from the lead's last display tick. Restarting at time zero repeats
                // the last frame just as the keyboard starts moving.
                progress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(duration, easing = easing),
                    sequentialAnimation = true,
                )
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
    return progress.value == 1f
}

/** The inset can settle before the surface redraws at the new composer position. */
internal suspend fun awaitEditLandingDraw(
    readMetrics: () -> EditImeMetrics,
    readDrawnGeometry: () -> ComposerEditFlightGeometry?,
) {
    withTimeoutOrNull(EDIT_MOTION_DEADLINE_BUFFER_MILLIS) {
        snapshotFlow {
            readDrawnGeometry()?.let { drawn ->
                drawn.progress == 1f && drawn.ime == readMetrics() && drawn.liftPx == 0f
            } == true
        }.first { it }
    }
}

/** Use the same duration bounds for the waiting lead and the main edit flight. */
private fun scaledEditFlightDuration(scale: Float): Double? =
    (COMPOSER_EDIT_MOTION_MILLIS.toDouble() * scale).takeIf {
        scale.isFinite() && scale > 0f && it <= EDIT_MAX_SCALED_FLIGHT_MILLIS
    }

/** Scales a duration by the motion duration scale, capped at the longest flight we allow. */
private fun scaledMillis(
    baseMillis: Long,
    scale: Float,
): Long = ceil(baseMillis.toDouble() * scale).toLong().coerceAtMost(EDIT_MAX_SCALED_FLIGHT_MILLIS)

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
    private var editorExtent = 0f
    private var sourceExtent: Float? = null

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
        shrinking: Boolean,
    ): Float? {
        val rtl = source.paragraphDirection == ResolvedTextDirection.Rtl
        if (destination != null && destination !== cachedDestLayout) {
            cachedDestLayout = destination
            cachedSameWrap = sameLineWrapping(source.layout, destination)
            editorExtent = if (cachedSameWrap) 0f else destination.lineExtent(rtl)
        }
        if (destination == null || cachedSameWrap) return null
        val bubble = source.frameBoundsOnScreen
        val text = source.textBoundsOnScreen
        return editReflowStart(
            if (rtl) text.right - bubble.left else bubble.right - text.left,
            if (rtl) editor.right - viewport.left else viewport.right - editor.left,
            editorExtent,
            shrinking,
        )
    }

    /** Inline controls can narrow the clip before reflow, even while the pill grows taller. */
    fun lineScale(
        layout: TextLayoutResult,
        clip: Rect,
        anchor: Float,
        rtl: Boolean,
    ): Float {
        val space = if (rtl) anchor - clip.left else clip.right - anchor
        if (space >= layout.size.width) return 1f
        val extent =
            if (layout === cachedDestLayout && !cachedSameWrap) {
                editorExtent
            } else {
                sourceExtent ?: layout.lineExtent(rtl).also { sourceExtent = it }
            }
        return editLineScale(space, extent)
    }

    /** Measure from the anchored edge once per layout, ignoring padding after short lines. */
    private fun TextLayoutResult.lineExtent(rtl: Boolean): Float {
        var extent = 0f
        for (line in 0 until lineCount) {
            extent = maxOf(extent, if (rtl) size.width - getLineLeft(line) else getLineRight(line))
        }
        return extent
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
