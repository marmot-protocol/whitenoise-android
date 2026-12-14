@file:Suppress("FunctionNaming") // Compose surface functions follow UpperCamelCase.

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.AppMotionCloseEasing
import dev.ipf.whitenoise.android.ui.common.AppMotionOpenEasing
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import kotlin.math.roundToInt

internal const val COMPOSER_SUGGESTION_OPEN_MILLIS = 240
internal const val COMPOSER_SUGGESTION_CLOSE_MILLIS = 180
internal const val COMPOSER_SUGGESTION_FILTER_RESIZE_MILLIS = 180

// Short sync window catches Android 11+ IME target arrival without freezing cold or floating keyboards.
internal const val COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS = 120L
private const val NANOS_PER_MILLI = 1_000_000L
private const val COMPOSER_SUGGESTION_START_SCALE = 0.97f
private const val COMMANDS_PENDING_IME_MAX_SHARE = 0.45f
private const val CENTER_PIVOT_FRACTION = 0.5f

// Never let a pending IME guess push the composer below regular-height headroom into compact inline mode.
private val CommandsPendingImeMinRemainingHeight = 480.dp

private val SuggestionRevealOrigin = TransformOrigin(CENTER_PIVOT_FRACTION, 1f)

/** Resolves the composer's bottom inset, including pending `/` keyboard height while IME target is arriving. */
@Suppress("LongParameterList")
internal fun composerBottomInsetWithPendingCommandsIme(
    appliesImePadding: Boolean,
    imeTargetBottom: Dp,
    navigationBottom: Dp,
    commandsImePending: Boolean,
    targetImePaneHeight: Dp,
    expectedKeyboardHeight: Dp,
    boundedHeight: Dp,
): Dp {
    if (!appliesImePadding) return navigationBottom
    val pending =
        composerPendingCommandsImeInset(commandsImePending, targetImePaneHeight, expectedKeyboardHeight, boundedHeight)
    return maxOf(imeTargetBottom, navigationBottom, pending)
}

/** Reserves expected keyboard height while `/` waits for Android to deliver the live IME target inset. */
internal fun composerPendingCommandsImeInset(
    commandsImePending: Boolean,
    targetImePaneHeight: Dp,
    expectedKeyboardHeight: Dp,
    boundedHeight: Dp,
): Dp =
    if (commandsImePending && targetImePaneHeight <= 0.dp) {
        val maxShare = boundedHeight * COMMANDS_PENDING_IME_MAX_SHARE
        val headroom = (boundedHeight - CommandsPendingImeMinRemainingHeight).coerceAtLeast(0.dp)
        minOf(expectedKeyboardHeight, maxShare, headroom).coerceAtLeast(0.dp)
    } else {
        0.dp
    }

/** Smoothly resizes suggestion lists as typed filters change their row count, snapping under reduced motion. */
internal fun Modifier.composerSuggestionFilterSize(motionEnabled: Boolean): Modifier =
    if (motionEnabled) {
        animateContentSize(
            animationSpec =
                tween(durationMillis = COMPOSER_SUGGESTION_FILTER_RESIZE_MILLIS, easing = AppMotionOpenEasing),
        )
    } else {
        this
    }

/** Tracks and auto-clears the short-lived `/` keyboard reservation once the IME target arrives or times out. */
@Composable
internal fun rememberComposerCommandsImePending(
    ownerKey: Any,
    targetImePaneHeight: Dp,
    showEmojiPane: Boolean,
): androidx.compose.runtime.MutableState<Boolean> {
    val pending = remember(ownerKey) { mutableStateOf(false) }
    LaunchedEffect(pending.value, targetImePaneHeight > 0.dp, showEmojiPane) {
        if (!pending.value) return@LaunchedEffect
        if (targetImePaneHeight > 0.dp || showEmojiPane) {
            pending.value = false
            return@LaunchedEffect
        }
        val startNanos = withFrameNanos { it }
        val timeoutNanos = COMPOSER_COMMANDS_IME_PENDING_TIMEOUT_MILLIS * NANOS_PER_MILLI
        var elapsedNanos = 0L
        while (elapsedNanos < timeoutNanos) {
            elapsedNanos = withFrameNanos { it } - startNanos
        }
        pending.value = false
    }
    return pending
}

/** Per-exit animation token so an interrupted close cannot clear a freshly reopened suggestion palette. */
internal class ComposerSuggestionExitSession(
    val startProgress: Float,
) {
    val progress = Animatable(startProgress)
    var done by mutableStateOf(false)
}

/**
 * Coordinates smooth reveal and inert ghost collapse for composer suggestion palettes (slash commands,
 * mentions, and emoji shortcodes). Live semantics and click targets vanish on Frame 0 of dismissal while
 * the recorded layer smoothly folds back into the composer edge.
 */
@Stable
internal class ComposerSuggestionRevealState(
    internal val layer: GraphicsLayer,
) {
    internal var captured: Boolean = false
    internal var widthPx: Int = 0
    internal var heightPx: Int = 0
    internal var lastPresent: Boolean = false
    internal var enter: Animatable<Float, *> = Animatable(1f)
    internal var exitSession: ComposerSuggestionExitSession? = null

    val exiting: Boolean
        get() = exitSession?.let { !it.done } == true

    internal val canReplayExit: Boolean
        get() = lastPresent && captured && heightPx > 0

    internal val enterProgressValue: Float
        get() = enter.value

    internal val exitProgressValue: Float
        get() = exitSession?.progress?.value ?: 0f

    internal fun nextEnterAnim(
        present: Boolean,
        motionEnabled: Boolean,
    ): Animatable<Float, *>? {
        if (!present) return null
        val start =
            when {
                !motionEnabled -> 1f
                exiting -> Snapshot.withoutReadObservation { exitProgressValue }.coerceIn(0f, 1f)
                !lastPresent -> 0f
                else -> Snapshot.withoutReadObservation { enterProgressValue }.coerceIn(0f, 1f)
            }
        return Animatable(start)
    }

    internal fun clearIfCurrent(expected: ComposerSuggestionExitSession) {
        if (exitSession !== expected) return
        expected.done = true
        captured = false
        widthPx = 0
        heightPx = 0
    }
}

@Composable
internal fun rememberComposerSuggestionRevealState(
    present: Boolean,
    motionEnabled: Boolean = rememberSystemAnimationsEnabled(),
): ComposerSuggestionRevealState {
    val layer = rememberGraphicsLayer()
    val state = remember(layer) { ComposerSuggestionRevealState(layer) }
    val previousExit = state.exitSession
    val enterAnim = remember(state, present, motionEnabled) { state.nextEnterAnim(present, motionEnabled) }
    val exitSession =
        remember(state, present, motionEnabled) {
            if (!present && motionEnabled && state.canReplayExit) {
                val start = Snapshot.withoutReadObservation { state.enterProgressValue }.coerceIn(0f, 1f)
                ComposerSuggestionExitSession(startProgress = start)
            } else {
                null
            }
        }
    if (enterAnim != null) state.enter = enterAnim
    state.exitSession = exitSession
    SideEffect {
        if (previousExit !== exitSession) previousExit?.done = true
        state.lastPresent = present
        if (!present && exitSession == null) {
            state.captured = false
            state.widthPx = 0
            state.heightPx = 0
        }
    }
    LaunchedEffect(state, enterAnim) {
        if (enterAnim != null && enterAnim.value < 1f) {
            val remaining = (1f - enterAnim.value).coerceIn(0f, 1f)
            val duration = (COMPOSER_SUGGESTION_OPEN_MILLIS * remaining).roundToInt().coerceAtLeast(1)
            enterAnim.animateTo(1f, tween(durationMillis = duration, easing = AppMotionOpenEasing))
        }
    }
    LaunchedEffect(state, exitSession) {
        if (exitSession == null) return@LaunchedEffect
        val duration = (COMPOSER_SUGGESTION_CLOSE_MILLIS * exitSession.startProgress).roundToInt().coerceAtLeast(1)
        try {
            exitSession.progress.animateTo(0f, tween(durationMillis = duration, easing = AppMotionCloseEasing))
        } finally {
            state.clearIfCurrent(exitSession)
        }
    }
    return state
}

/**
 * Wraps a composer suggestion palette so it unfolds upward out of the composer edge on open and collapses
 * as an inert layer on close. Emits no layout node when completely hidden so [ComposerContentLayout] never
 * reserves unused suggestion space.
 */
@Composable
internal fun ComposerSuggestionReveal(
    present: Boolean,
    modifier: Modifier = Modifier,
    motionEnabled: Boolean = rememberSystemAnimationsEnabled(),
    content: @Composable () -> Unit,
) {
    val state = rememberComposerSuggestionRevealState(present = present, motionEnabled = motionEnabled)
    if (present) {
        Box(
            modifier =
                modifier
                    .composerSuggestionRevealLayout { state.enterProgressValue }
                    .composerSuggestionRecordLayer(state),
        ) {
            content()
        }
    } else if (state.exiting) {
        Box(modifier = modifier.composerSuggestionExitGhost(state))
    }
}

private fun Modifier.composerSuggestionRevealLayout(progress: () -> Float): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints)
        val p = progress().coerceIn(0f, 1f)
        if (p >= 1f) {
            layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
        } else {
            val revealedHeight = (placeable.height * p).roundToInt().coerceIn(0, placeable.height)
            layout(placeable.width, revealedHeight) {
                placeable.placeRelativeWithLayer(0, 0) {
                    alpha = p
                    val scale = COMPOSER_SUGGESTION_START_SCALE + (1f - COMPOSER_SUGGESTION_START_SCALE) * p
                    scaleX = scale
                    scaleY = scale
                    transformOrigin = SuggestionRevealOrigin
                }
            }
        }
    }

private fun Modifier.composerSuggestionRecordLayer(state: ComposerSuggestionRevealState): Modifier =
    drawWithContent {
        val width = size.width.toInt()
        val height = size.height.toInt()
        if (width > 0 && height > 0) {
            state.layer.alpha = 1f
            state.layer.record(size = IntSize(width, height)) {
                this@drawWithContent.drawContent()
            }
            state.captured = true
            state.widthPx = width
            state.heightPx = height
            drawLayer(state.layer)
        } else {
            drawContent()
        }
    }

private fun Modifier.composerSuggestionExitGhost(state: ComposerSuggestionRevealState): Modifier =
    layout { measurable, constraints ->
        val p = state.exitProgressValue.coerceIn(0f, 1f)
        val width = state.widthPx.coerceIn(constraints.minWidth, constraints.maxWidth)
        val height = (state.heightPx * p).roundToInt().coerceIn(constraints.minHeight, constraints.maxHeight)
        val placeable = measurable.measure(Constraints.fixed(width, height))
        layout(width, height) { placeable.place(0, 0) }
    }.drawBehind {
        if (!state.captured) return@drawBehind
        val p = state.exitProgressValue.coerceIn(0f, 1f)
        if (p <= 0f) return@drawBehind
        val scale = COMPOSER_SUGGESTION_START_SCALE + (1f - COMPOSER_SUGGESTION_START_SCALE) * p
        clipRect {
            scale(scaleX = scale, scaleY = scale, pivot = Offset(size.width * CENTER_PIVOT_FRACTION, size.height)) {
                state.layer.alpha = p
                drawLayer(state.layer)
            }
        }
    }
