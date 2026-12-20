package dev.ipf.whitenoise.android.ui.common

import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics

/** The timing of an anchored surface traveling to its destination or returning to its source. */
internal enum class SurfaceMotion(
    val durationMillis: Int,
    val easing: Easing,
) {
    Open(APP_MOTION_OPEN_MILLIS, AppMotionOpenEasing),
    Close(APP_MOTION_CLOSE_MILLIS, AppMotionCloseEasing),
    ;

    fun <T> spec(): TweenSpec<T> = tween(durationMillis, easing = easing)
}

private const val PAGE_EXIT_MILLIS = 100
private const val PAGE_SLIDE_DIVISOR = 4
internal val PageExitFade = tween<Float>(PAGE_EXIT_MILLIS, easing = LinearEasing)
internal val PageEntryFade =
    tween<Float>(
        durationMillis = APP_MOTION_OPEN_MILLIS - PAGE_EXIT_MILLIS,
        easing = AppMotionOpenEasing,
    )

/**
 * Returns whether an animated surface page should accept input. The entering destination page accepts input
 * immediately with no entry delay, while the departing page loses input at once to prevent duplicate taps.
 */
@Composable
internal fun AnimatedContentScope.surfacePageAcceptsInput(
    @Suppress("UNUSED_PARAMETER") motion: Boolean,
    current: Boolean,
): Boolean = current

/**
 * Block pointer, key and accessibility actions without changing the controls' appearance or trapping Back. Place it
 * before the node's own semantics modifiers: the inactive guard clears only semantics set after it and in children.
 */
@Composable
internal fun Modifier.pageInputGuard(active: Boolean): Modifier {
    // A pointer stays on its original hit path until Up. Keep the guard installed across page changes.
    val enabled = rememberUpdatedState(active)
    return pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (!enabled.value) event.changes.forEach { it.consume() }
            }
        }
    }.onPreviewKeyEvent { event -> !enabled.value && event.key != Key.Back && event.key != Key.Escape }
        .then(if (active) Modifier else Modifier.clearAndSetSemantics {})
}

/** Keep the outgoing heading readable until it fades, then bring in the new page without stacking text. */
internal fun surfacePageTransition(
    motion: Boolean,
    forward: Boolean,
    targetZIndex: Float = 0f,
): ContentTransform {
    if (!motion) {
        return ContentTransform(
            EnterTransition.None,
            ExitTransition.None,
            targetContentZIndex = targetZIndex,
            sizeTransform = SizeTransform(clip = true) { _, _ -> snap() },
        )
    }
    val sign = if (forward) 1 else -1
    val enter =
        slideInHorizontally(SurfaceMotion.Open.spec()) { width -> sign * width / PAGE_SLIDE_DIVISOR } +
            fadeIn(PageEntryFade)
    val exit =
        slideOutHorizontally(SurfaceMotion.Close.spec()) { width -> -sign * width / PAGE_SLIDE_DIVISOR } +
            fadeOut(PageExitFade)
    return ContentTransform(
        enter,
        exit,
        targetContentZIndex = targetZIndex,
        sizeTransform = SizeTransform(clip = true) { _, _ -> SurfaceMotion.Open.spec() },
    )
}
