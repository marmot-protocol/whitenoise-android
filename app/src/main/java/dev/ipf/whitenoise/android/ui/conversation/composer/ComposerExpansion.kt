package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.RetainedComposerExpansion
import dev.ipf.whitenoise.android.state.RetainedComposerExpansionMode
import kotlin.math.abs

internal const val COMPOSER_EXPANSION_ANIMATION_MILLIS = 220

// Independent padding and editor measurements round to pixels at different boundaries.
private const val COMPOSER_HEIGHT_ROUNDING_TOLERANCE_PX = 2f

internal enum class ComposerExpansionMode {
    Automatic,
    Manual,
    FullScreen,
}

internal data class ComposerExpansionState(
    val mode: ComposerExpansionMode = ComposerExpansionMode.Automatic,
    val manualHeightPx: Float? = null,
)

/** Stable account/conversation key shared by every composer surface for one draft owner. */
internal fun composerDraftOwnerKey(
    accountRef: String?,
    groupIdHex: String,
): Pair<String?, String> = accountRef to groupIdHex

/** Converts live pixels to the density-independent value safe for retained UI state. */
internal fun ComposerExpansionState.toRetainedPreference(density: Density): RetainedComposerExpansion? =
    when (mode) {
        ComposerExpansionMode.Automatic -> null
        ComposerExpansionMode.FullScreen ->
            RetainedComposerExpansion(
                mode = RetainedComposerExpansionMode.FullScreen,
                manualHeightDp = null,
            )
        ComposerExpansionMode.Manual -> {
            val heightDp =
                manualHeightPx
                    ?.takeIf { it.isFinite() && it > 0f }
                    ?.let { with(density) { it.toDp().value } }
            heightDp?.let {
                RetainedComposerExpansion(
                    mode = RetainedComposerExpansionMode.Manual,
                    manualHeightDp = it,
                )
            }
        }
    }

/** Rehydrates retained dp geometry into the current density; viewport clamping remains live. */
internal fun RetainedComposerExpansion.toComposerExpansionState(density: Density): ComposerExpansionState =
    when (mode) {
        RetainedComposerExpansionMode.FullScreen ->
            ComposerExpansionState(mode = ComposerExpansionMode.FullScreen)
        RetainedComposerExpansionMode.Manual ->
            ComposerExpansionState(
                mode = ComposerExpansionMode.Manual,
                manualHeightPx = manualHeightDp?.let { with(density) { it.dp.toPx() } },
            )
    }

internal fun composerHeightAnimationDurationMillis(
    mode: ComposerExpansionMode,
    dragActive: Boolean,
    discreteTransitionActive: Boolean,
): Int =
    if (dragActive || (mode == ComposerExpansionMode.Automatic && !discreteTransitionActive)) {
        0
    } else {
        COMPOSER_EXPANSION_ANIMATION_MILLIS
    }

private fun normalizedMaximumHeight(maximumHeightPx: Float): Float = maximumHeightPx.coerceAtLeast(0f)

private fun normalizedMinimumHeight(
    minimumHeightPx: Float,
    maximumHeightPx: Float,
): Float = minimumHeightPx.coerceIn(0f, normalizedMaximumHeight(maximumHeightPx))

/**
 * Resolves the visible composer height. Automatic mode follows the text field;
 * manual and full-screen modes stay inside the live safe viewport.
 */
internal fun composerHeightPx(
    state: ComposerExpansionState,
    automaticHeightPx: Float,
    minimumManualHeightPx: Float,
    maximumHeightPx: Float,
): Float {
    val maximum = normalizedMaximumHeight(maximumHeightPx)
    val automatic = normalizedMinimumHeight(automaticHeightPx, maximum)
    val manualMinimum = normalizedMinimumHeight(minimumManualHeightPx, maximum)
    return when (state.mode) {
        ComposerExpansionMode.Automatic -> automatic
        ComposerExpansionMode.Manual -> state.manualHeightPx?.coerceIn(manualMinimum, maximum) ?: automatic
        ComposerExpansionMode.FullScreen -> maximum
    }
}

/** A negative vertical drag grows the composer; a positive drag shrinks it. */
internal fun dragComposerHeight(
    state: ComposerExpansionState,
    dragDeltaYPx: Float,
    automaticHeightPx: Float,
    minimumManualHeightPx: Float,
    maximumHeightPx: Float,
): ComposerExpansionState {
    val maximum = normalizedMaximumHeight(maximumHeightPx)
    val minimum = normalizedMinimumHeight(minimumManualHeightPx, maximum)
    val dragMinimum = minOf(minimum, normalizedMinimumHeight(automaticHeightPx, maximum))
    // An already compact automatic row cannot shrink further; do not grow it just to enter Manual.
    val alreadyCompact = automaticHeightPx <= minimum + COMPOSER_HEIGHT_ROUNDING_TOLERANCE_PX
    if (state.mode == ComposerExpansionMode.Automatic && alreadyCompact && dragDeltaYPx >= 0f) {
        return state
    }
    val nextHeight =
        (
            composerHeightPx(
                state = state,
                automaticHeightPx = automaticHeightPx,
                minimumManualHeightPx = dragMinimum,
                maximumHeightPx = maximum,
            ) - dragDeltaYPx
        ).coerceIn(dragMinimum, maximum)
    return ComposerExpansionState(
        mode = ComposerExpansionMode.Manual,
        manualHeightPx = nextHeight,
    )
}

/**
 * Preserve the exact release height except near either endpoint, where a small
 * deadband makes the minimum, automatic content height and full-screen destinations easy to land on.
 */
internal fun settleComposerHeight(
    state: ComposerExpansionState,
    automaticHeightPx: Float,
    minimumManualHeightPx: Float,
    maximumHeightPx: Float,
    deadbandPx: Float,
): ComposerExpansionState {
    val maximum = normalizedMaximumHeight(maximumHeightPx)
    val automatic = normalizedMinimumHeight(automaticHeightPx, maximum)
    val minimum = normalizedMinimumHeight(minimumManualHeightPx, maximum)
    val height =
        composerHeightPx(
            state = state,
            automaticHeightPx = automatic,
            minimumManualHeightPx = minOf(minimum, automatic),
            maximumHeightPx = maximum,
        )
    val equivalentMinimum = abs(automatic - minimum) <= COMPOSER_HEIGHT_ROUNDING_TOLERANCE_PX
    return when {
        state.mode == ComposerExpansionMode.Automatic -> ComposerExpansionState()
        equivalentMinimum && abs(height - automatic) <= deadbandPx -> ComposerExpansionState()
        abs(height - automatic) <= deadbandPx && abs(height - automatic) < abs(height - minimum) ->
            ComposerExpansionState()
        abs(height - minimum) <= deadbandPx -> ComposerExpansionState(ComposerExpansionMode.Manual, minimum)
        abs(height - automatic) <= deadbandPx -> ComposerExpansionState()
        abs(maximum - height) <= deadbandPx ->
            ComposerExpansionState(mode = ComposerExpansionMode.FullScreen)
        else -> ComposerExpansionState(ComposerExpansionMode.Manual, height.coerceAtLeast(minimum))
    }
}

/** The accessible tap path always toggles between the current height and full screen. */
internal fun toggleComposerFullScreen(state: ComposerExpansionState): ComposerExpansionState =
    if (state.mode == ComposerExpansionMode.FullScreen) {
        ComposerExpansionState()
    } else {
        ComposerExpansionState(mode = ComposerExpansionMode.FullScreen)
    }

/** Seeds a height drag from the live visible height when interrupting a discrete toggle or Manual mode. */
internal fun dragStartComposerExpansion(
    current: ComposerExpansionState,
    visibleHeightPx: Float,
    transitionActive: Boolean,
): ComposerExpansionState =
    when {
        transitionActive && visibleHeightPx > 0f ->
            ComposerExpansionState(ComposerExpansionMode.Manual, visibleHeightPx)
        current.mode == ComposerExpansionMode.Manual -> current.copy(manualHeightPx = visibleHeightPx)
        else -> current
    }

/** True when a height change or deadband/cancel settle needs a smooth transition from [visibleHeightPx]. */
internal fun shouldAnimateComposerHeightTransition(
    stateChanged: Boolean,
    visibleHeightPx: Float,
    targetHeightPx: Float?,
): Boolean =
    stateChanged ||
        (visibleHeightPx > 0f && targetHeightPx != null && abs(visibleHeightPx - targetHeightPx) > 1f)

/** Computes the settled expansion state and its target pixel height in one call. */
@Suppress("LongParameterList")
internal fun settleComposerHeightWithTarget(
    dragState: ComposerExpansionState?,
    current: ComposerExpansionState,
    automaticHeightPx: Float,
    minimumManualHeightPx: Float,
    maximumHeightPx: Float,
    deadbandPx: Float,
): Pair<ComposerExpansionState, Float> {
    val settled =
        settleComposerHeight(
            state = dragState ?: current,
            automaticHeightPx = automaticHeightPx,
            minimumManualHeightPx = minimumManualHeightPx,
            maximumHeightPx = maximumHeightPx,
            deadbandPx = deadbandPx,
        )
    val targetPx = composerHeightPx(settled, automaticHeightPx, minimumManualHeightPx, maximumHeightPx)
    return settled to targetPx
}

/** Resolves the restored expansion state and its target pixel height after a cancelled height drag. */
internal fun restoreComposerHeightWithTarget(
    current: ComposerExpansionState,
    automaticHeightPx: Float,
    minimumManualHeightPx: Float,
    maximumHeightPx: Float,
): Pair<ComposerExpansionState, Float> {
    val targetPx = composerHeightPx(current, automaticHeightPx, minimumManualHeightPx, maximumHeightPx)
    return current to targetPx
}
