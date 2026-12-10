package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clipScrollableContainer
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.navigation.LocalFloatingDictationClearance
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** History that stays visible above a lifted transcript in a short window. */
private val MIN_VISIBLE_HISTORY = 48.dp

/**
 * Lets the reader pull the newest rows above the floating dictation capsule.
 *
 * The capsule floats over the transcript, so its arrival, growth and exit never move a row. At
 * the newest edge, the part of an upward drag the list cannot consume lifts the transcript by up
 * to the capsule's clearance. Downward movement lowers it again before history scrolls. A release
 * part way settles toward the direction the reader was moving, and the lift glides back down when
 * the capsule leaves.
 */
@Stable
internal class ConversationFloatingCapsuleReveal(
    private val scope: CoroutineScope,
) : NestedScrollConnection {
    /** The requested capsule clearance, before a short viewport limits it. */
    internal var requestedClearance by mutableStateOf(0.dp)

    /** How far the transcript may rise above its resting newest edge. */
    var limitPx by mutableFloatStateOf(0f)
        private set

    /** How far the reader has currently lifted the transcript. */
    var liftPx by mutableFloatStateOf(0f)
        private set

    private val lift = Animatable(0f)
    private var draggedSinceSettle = false
    private var settle: Job? = null
    private var settleTarget = 0f

    /** Applies the measured limit, lowering a lift or settle the smaller limit no longer allows. */
    fun updateLimit(limit: Float) {
        // Read current lift/limit without subscribing the layout pass to liftPx animation frames.
        Snapshot.withoutReadObservation {
            if (limit == limitPx) return
            limitPx = limit
            if (liftPx > limit || (settle?.isActive == true && settleTarget > limit)) settleTo(limit)
        }
    }

    /**
     * Lowers the lift once the list leaves its newest edge. A reader's drag has already lowered it
     * by then, so only navigation, such as a jump to a quoted message, still finds it raised.
     */
    fun onNewestEdgeLeft() {
        if (liftPx > 0f) settleTo(0f)
    }

    override fun onPreScroll(
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        // A downward finger heads into history, which first lowers a lifted transcript.
        if (available.y <= 0f || liftPx <= 0f) return Offset.Zero
        settle?.cancel()
        val lowered = minOf(available.y, liftPx)
        liftPx -= lowered
        draggedSinceSettle = true
        return Offset(0f, lowered)
    }

    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset {
        // Only the reader's own drag lifts the transcript; a fling that reaches the newest edge stops there.
        val room = limitPx - liftPx
        if (source != NestedScrollSource.UserInput || available.y >= 0f || room <= 0f) return Offset.Zero
        settle?.cancel()
        val lifted = minOf(-available.y, room)
        liftPx += lifted
        draggedSinceSettle = true
        return Offset(0f, -lifted)
    }

    override suspend fun onPreFling(available: Velocity): Velocity {
        if (liftPx > limitPx) settleTo(limitPx)
        if (liftPx <= 0f || liftPx >= limitPx) return Velocity.Zero
        return when {
            // Downward fling deltas lower the lift through onPreScroll before history scrolls.
            available.y > 0f -> Velocity.Zero
            available.y < 0f -> {
                settleTo(limitPx, velocity = -available.y)
                available
            }
            else -> {
                settleTo(if (liftPx * 2 >= limitPx) limitPx else 0f)
                Velocity.Zero
            }
        }
    }

    override suspend fun onPostFling(
        consumed: Velocity,
        available: Velocity,
    ): Velocity {
        // A short downward fling can stop with the transcript part way up; finish lowering it.
        if (settle?.isActive == true) return Velocity.Zero
        if (liftPx > limitPx) {
            settleTo(limitPx)
        } else if (liftPx > 0f && liftPx < limitPx) {
            settleTo(0f)
        }
        return Velocity.Zero
    }

    private fun settleTo(
        target: Float,
        velocity: Float? = null,
    ) {
        settle?.cancel()
        settleTarget = target
        val start = liftPx
        settle =
            scope.launch {
                val upper = maxOf(limitPx, start, target)
                lift.updateBounds(lowerBound = 0f, upperBound = upper)
                if (draggedSinceSettle) {
                    lift.snapTo(start.coerceIn(0f, upper))
                    draggedSinceSettle = false
                }
                val initialVelocity = velocity ?: lift.velocity
                lift.animateTo(
                    targetValue = target.coerceIn(0f, upper),
                    animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                    initialVelocity = initialVelocity,
                ) { liftPx = value }
                liftPx = lift.value
            }
    }
}

/** A retained outgoing route keeps the clearance of its last current composition. */
@Composable
internal fun rememberConversationFloatingCapsuleReveal(listState: LazyListState): ConversationFloatingCapsuleReveal {
    val scope = rememberCoroutineScope()
    val reveal = remember(scope) { ConversationFloatingCapsuleReveal(scope) }
    val current = LocalControlHandoffEndpointCurrent.current
    val clearance = LocalFloatingDictationClearance.current
    SideEffect { if (current) reveal.requestedClearance = clearance }
    LaunchedEffect(reveal, listState) {
        // The reversed list scrolls backward toward its newest row.
        snapshotFlow { listState.canScrollBackward }.collect { awayFromNewest ->
            if (awayFromNewest) reveal.onNewestEdgeLeft()
        }
    }
    return reveal
}

/**
 * Lifts the transcript inside its vertical bounds while the reader pulls it above the capsule.
 *
 * Apply inside the edge fade, so the fade stays fixed over the composer while rows rise. A short
 * window keeps [MIN_VISIBLE_HISTORY] of history visible above the composer.
 */
internal fun Modifier.floatingCapsuleReveal(
    reveal: ConversationFloatingCapsuleReveal,
    composerOverlap: Dp,
): Modifier =
    layout { measurable, constraints ->
        val reserved = (composerOverlap + CONVERSATION_TIMELINE_TAIL_GAP + MIN_VISIBLE_HISTORY).roundToPx()
        val remaining = (constraints.maxHeight - reserved).coerceAtLeast(0)
        reveal.updateLimit(minOf(reveal.requestedClearance.roundToPx(), remaining).toFloat())
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }.clipScrollableContainer(Orientation.Vertical)
        .nestedScroll(reveal)
        .graphicsLayer { translationY = -reveal.liftPx }
