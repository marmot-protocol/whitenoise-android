package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.animation.core.FloatSpringSpec
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.offset
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

private const val MENU_IME_RESTORE_TIMEOUT_MILLIS = 1_500L
private const val MENU_IME_SPRING_VISIBILITY_THRESHOLD = 0.5f
private const val NANOS_PER_MILLIS = 1_000_000L

/** Reads the keyboard height already reserved by the conversation scaffold. */
internal val LocalConversationHeldImeBottom = compositionLocalOf<(() -> Dp)?> { null }

/** A closed keyboard creates no hold; a visible handoff may still end at zero. */
internal fun captureMenuImeBackdrop(
    displayedBottom: Int?,
    liveBottom: Int,
): Int? = displayedBottom ?: liveBottom.takeIf { it > 0 }

/**
 * [captureMenuImeBackdrop] for the held-inset reader, read once at the call. Call it from an event
 * handler: a read in composition would recompose the caller on every frame of the hand-back.
 */
internal fun captureMenuImeBackdrop(
    displayedReader: (() -> Int)?,
    liveBottom: Int,
): Int? = captureMenuImeBackdrop(displayedReader?.invoke(), liveBottom)

/**
 * The inset reader the conversation presents: a settings route's outgoing inset, which stays fixed, or
 * else the menu hand-back's reader. A reader, not a value, because the hand-back animates it on every
 * frame and only layout reads it.
 */
@Composable
internal fun presentedMenuImeBottom(
    outgoingBottom: Int?,
    displayedBottom: (() -> Int)?,
): (() -> Int)? {
    val navigation = WindowInsets.navigationBars
    val density = LocalDensity.current
    return remember(outgoingBottom, displayedBottom, navigation, density) {
        val held = outgoingBottom?.let { value -> { value } } ?: displayedBottom
        held?.let { read -> { maxOf(read(), navigation.getBottom(density)) } }
    }
}

/** A held keyboard includes the gesture bar even while the live IME hides. Leave side insets alone. */
@Composable
internal fun Modifier.consumeHeldImeInsets(): Modifier =
    consumeWindowInsets(WindowInsets.ime)
        .consumeWindowInsets(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))

/** Converts the held inset to dp when the bottom bar reads it. */
@Composable
internal fun Density.heldImeBottomDp(bottom: (() -> Int)?): (() -> Dp)? =
    remember(this, bottom) {
        bottom?.let { readBottom -> { readBottom().toDp() } }
    }

/**
 * Hold menu geometry, then hand it back only at the same live IME height. Returns a reader for the held
 * inset, or null when the live IME owns it. Read it in layout or draw: reading it in composition would
 * recompose the caller on every frame of the hand-back. Only ownership, [frozenBottom], is read in
 * composition; [returning] is observed in the effect, so starting the hand-back does not recompose the caller.
 */
@Composable
internal fun animatedMenuImeBackdrop(
    frozenBottom: Int?,
    returning: () -> Boolean,
    liveBottom: () -> Int,
    onReleased: () -> Unit,
): (() -> Int)? {
    val readReturning by rememberUpdatedState(returning)
    val readLiveBottom by rememberUpdatedState(liveBottom)
    val release by rememberUpdatedState(onReleased)
    val bottom = remember(frozenBottom) { mutableFloatStateOf((frozenBottom ?: 0).toFloat()) }
    LaunchedEffect(frozenBottom) {
        if (frozenBottom == null) return@LaunchedEffect
        // Observe the return and its animation frames in the effect, not the conversation composition.
        // A cleared flag cancels the return where it stands: a menu reopened mid-return captures that displayed height.
        snapshotFlow { readReturning() }.collectLatest { isReturning ->
            if (isReturning) {
                animateMenuImeBottomToLive(bottom, readLiveBottom)
                release()
            }
        }
    }
    // The held inset until the return starts, then each animation frame.
    val readHeld: () -> Int = remember(bottom) { { bottom.floatValue.roundToInt() } }
    // Null, rather than zero, identifies ownership: zero is a valid animated
    // endpoint when restoration fails or the keyboard closes during handoff.
    return readHeld.takeIf { frozenBottom != null }
}

/**
 * Tracks a moving live IME inset continuously with a critically damped spring, reading [readLiveBottom]
 * on each frame without restarting frame timing so per-frame IME updates preserve velocity and never stall.
 */
private suspend fun animateMenuImeBottomToLive(
    bottom: MutableFloatState,
    readLiveBottom: () -> Int,
) {
    val scale = coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f
    if (scale <= 0f) {
        bottom.floatValue = readLiveBottom().toFloat()
        return
    }
    val spring =
        FloatSpringSpec(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow,
            visibilityThreshold = MENU_IME_SPRING_VISIBILITY_THRESHOLD,
        )
    var velocity = 0f
    var remainderNanos = 0L
    var lastFrameNanos = withFrameNanos { it }
    val initialTarget = readLiveBottom().toFloat()
    var settled = spring.getDurationNanos(bottom.floatValue, initialTarget, velocity) == 0L
    if (settled) bottom.floatValue = initialTarget
    while (!settled) {
        val frameNanos = withFrameNanos { it }
        val rawDtNanos = (frameNanos - lastFrameNanos).coerceAtLeast(0L)
        lastFrameNanos = frameNanos
        val scaledNanos = if (scale == 1f) rawDtNanos else (rawDtNanos / scale).toLong()
        val totalNanos = scaledNanos + remainderNanos
        // FloatSpringSpec truncates sample times to whole ms; carry sub-ms remainders across frames.
        val dtNanos = (totalNanos / NANOS_PER_MILLIS) * NANOS_PER_MILLIS
        remainderNanos = totalNanos - dtNanos
        val current = bottom.floatValue
        val target = readLiveBottom().toFloat()
        val remainingDuration = spring.getDurationNanos(current, target, velocity)
        if (remainingDuration == 0L || dtNanos >= remainingDuration) {
            bottom.floatValue = target
            settled = true
        } else if (dtNanos > 0L) {
            bottom.floatValue = spring.getValueFromNanos(dtNanos, current, target, velocity)
            velocity = spring.getVelocityFromNanos(dtNanos, current, target, velocity)
        }
    }
}

/**
 * Pads the bottom by the inset [bottom] reads, in pixels, like `Modifier.padding(bottom = …)`. The read
 * happens during layout, so an animating inset relayouts the content without recomposing the caller.
 */
internal fun Modifier.heldImeBottomPadding(bottom: () -> Int): Modifier =
    layout { measurable, constraints ->
        val inset = bottom().coerceAtLeast(0)
        val placeable = measurable.measure(constraints.offset(vertical = -inset))
        layout(placeable.width, constraints.constrainHeight(placeable.height + inset)) { placeable.place(0, 0) }
    }

/** Give keyboard restoration a bounded chance before returning to its live inset. */
internal suspend fun awaitMenuImeRestore(
    readInset: () -> Int,
    readTargetInset: () -> Int,
    awaitFrame: suspend () -> Unit,
) {
    withTimeoutOrNull(MENU_IME_RESTORE_TIMEOUT_MILLIS) {
        snapshotFlow { readInset() > 0 || readTargetInset() > 0 }.first { it }
        awaitImeInsetAtTarget(
            requireOpen = true,
            readInset = readInset,
            readTargetInset = readTargetInset,
            awaitFrame = awaitFrame,
        )
    }
}
