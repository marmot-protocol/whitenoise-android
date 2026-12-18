package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.conversation.ComposerSendFlight
import kotlinx.coroutines.flow.first

/**
 * Whether the pill lays out its editing row. A dismiss in progress treats lingering focus as already
 * gone, so the compact row starts animating with the keyboard instead of after it; text, a forced
 * layout or a non-automatic height still keep the editing row.
 */
internal fun composerEditingRequested(
    focused: Boolean,
    hasText: Boolean,
    forceEditingLayout: Boolean,
    mode: ComposerExpansionMode,
    dismissInProgress: Boolean,
): Boolean =
    (focused && !dismissInProgress) ||
        hasText ||
        forceEditingLayout ||
        mode != ComposerExpansionMode.Automatic

/** Accepted sends snap the backing state; the rendered state takes its progress from the shared flight. */
internal fun <T> composerGeometrySpec(
    collapsedBySend: Boolean,
    durationMillis: Int,
    easing: Easing,
    animationsEnabled: Boolean = true,
): AnimationSpec<T> = if (!animationsEnabled || collapsedBySend) snap() else tween(durationMillis, easing = easing)

/** Composable wrapper applying the active reduced-motion setting to [composerGeometrySpec]. */
@Composable
internal fun <T> rememberComposerGeometrySpec(collapsedBySend: Boolean): AnimationSpec<T> =
    composerGeometrySpec(
        collapsedBySend = collapsedBySend,
        durationMillis = COMPOSER_EXPANSION_ANIMATION_MILLIS,
        easing = FastOutSlowInEasing,
        animationsEnabled = rememberSystemAnimationsEnabled(),
    )

/** Keeps the last visible geometry as the origin and interpolates it from the accepted send's clock. */
@Composable
internal fun <T> rememberSendCollapseGeometry(
    flight: ComposerSendFlight?,
    normal: State<T>,
    target: T,
    interpolate: (T, T, Float) -> T,
): State<T> {
    if (flight == null) return normal
    val start = remember(flight, normal) { Snapshot.withoutReadObservation { normal.value } }
    return remember(flight, start, target) {
        derivedStateOf { interpolate(start, target, flight.progress.value) }
    }
}

/** Waits for the send's height curve, or drives the ordinary discrete viewport transition. */
internal suspend fun awaitComposerHeightTransition(
    height: Animatable<Float, AnimationVector1D>,
    target: Float,
    flight: ComposerSendFlight?,
    mode: ComposerExpansionMode,
    dragActive: Boolean,
) {
    if (flight != null) {
        snapshotFlow { flight.progress.value }.first { it == 1f }
    } else {
        val duration = composerHeightAnimationDurationMillis(mode, dragActive, discreteTransitionActive = true)
        height.animateTo(target, tween(duration, easing = FastOutSlowInEasing))
    }
}
