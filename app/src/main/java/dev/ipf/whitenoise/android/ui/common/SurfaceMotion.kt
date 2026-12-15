package dev.ipf.whitenoise.android.ui.common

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
        delayMillis = PAGE_EXIT_MILLIS,
        easing = AppMotionOpenEasing,
    )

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
