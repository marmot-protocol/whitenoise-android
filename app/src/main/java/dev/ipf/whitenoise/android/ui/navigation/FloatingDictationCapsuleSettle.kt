package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Capsule height below which [FloatingControlGap] scales down to 0 so exit/entrance has no final step-jump. */
internal val FloatingControlGapRampHeight = 24.dp

/** Scales [FloatingControlGap] continuously down to zero as the capsule collapses into its corner. */
internal fun Density.floatingControlGapPx(capsuleHeightPx: Int): Int {
    if (capsuleHeightPx <= 0) return 0
    val fraction = (capsuleHeightPx.toFloat() / FloatingControlGapRampHeight.toPx()).coerceIn(0f, 1f)
    return (FloatingControlGap.roundToPx() * fraction).roundToInt()
}

/**
 * Glides the floating capsule from its previous slot when bottom chrome appears or leaves, on the floating
 * control clock. The published capsule bounds include [painted], so overlays stacked above the capsule
 * follow the glide frame by frame instead of running a clock of their own.
 */
internal class CapsuleSettle(
    private val scope: CoroutineScope,
    private val motionEnabled: Boolean,
) {
    private val offset = Animatable(0f)

    /** The current glide, read lazily by whoever paints or stacks against the capsule. */
    val painted: State<Float> get() = offset.asState()
    private var lastY: Int? = null
    private var lastGeneration = 0
    private var lastRouteGeneration = 0

    /** Clears remembered placement when no capsule is shown so a later session never glides from an old one. */
    fun reset() {
        lastY = null
        if (Snapshot.withoutReadObservation { offset.value } != 0f) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { offset.snapTo(0f) }
        }
    }

    /**
     * Updates the glide for a capsule placed at [y] without reading [offset] into the caller's layout snapshot.
     */
    fun update(
        y: Int,
        generation: Int,
        routeGeneration: Int,
        follow: Boolean,
    ) {
        val previous = lastY
        val chromeChanged = generation != lastGeneration
        val routeChanged = routeGeneration != lastRouteGeneration
        lastY = y
        lastGeneration = generation
        lastRouteGeneration = routeGeneration
        val glide = chromeChanged && !routeChanged && !follow && motionEnabled
        val currentOffset = Snapshot.withoutReadObservation { offset.value }
        when {
            glide && previous != null && y > previous -> {
                val from = currentOffset + (previous - y)
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    offset.snapTo(from)
                    offset.animateTo(0f, floatingControlMotionSpec())
                }
            }
            (routeChanged || follow || previous != y) && currentOffset != 0f -> {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { offset.snapTo(0f) }
            }
        }
    }
}

@Composable
internal fun rememberCapsuleSettle(): CapsuleSettle {
    val scope = rememberCoroutineScope()
    val motionEnabled = rememberSystemAnimationsEnabled()
    return remember(scope, motionEnabled) { CapsuleSettle(scope, motionEnabled) }
}
