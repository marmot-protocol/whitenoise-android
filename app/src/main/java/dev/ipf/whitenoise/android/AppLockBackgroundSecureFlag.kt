package dev.ipf.whitenoise.android

import android.app.Activity
import android.os.Build
import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.ui.common.releaseSecureFlag
import dev.ipf.whitenoise.android.ui.common.retainSecureFlag

/**
 * The Activity's own `FLAG_SECURE` reference under App Lock. Recents captures its snapshot while the Activity pauses
 * or stops, before Compose can draw the lock cover on the next foreground, so the reference is taken on the way out
 * and given back once the Activity is on screen with no cover. Protected screens and the screenshot preference hold
 * their own references, which this one never touches.
 */
internal class AppLockBackgroundSecureFlag(
    private val window: () -> Window,
) {
    private var retained = false

    /** Takes the reference once, and only while App Lock is [required]. */
    fun retainIf(required: Boolean) {
        if (required && !retained) {
            window().retainSecureFlag()
            retained = true
        }
    }

    /** Gives the reference back, unless the lock cover still stands between the user and the app. */
    fun releaseUnless(coverVisible: Boolean) {
        if (!coverVisible) release()
    }

    /** Gives the reference back outright, for an unlock that just succeeded or an Activity that is going away. */
    fun release() {
        if (retained) {
            window().releaseSecureFlag()
            retained = false
        }
    }
}

/**
 * Gives [flag] back when the lock cover clears while the Activity stays resumed. A deferred credential check can
 * clear the cover with no unlock and no pause and resume to follow, so the Activity's own callbacks alone would
 * leave the window secure for the rest of that foreground session. A cover that clears while the Activity is paused
 * keeps the reference for the Recents snapshot, and the next resume gives it back.
 */
@Suppress("FunctionNaming")
@Composable
internal fun AppLockBackgroundSecureFlagRelease(
    flag: AppLockBackgroundSecureFlag,
    coverVisible: () -> Boolean,
) {
    // Keyed on the composed value so a cleared cover re-runs the effect, which reads the cover as it stands then. A
    // resume can land before the content recomposes, and a captured value would release under a cover just raised.
    LifecycleResumeEffect(flag, coverVisible()) {
        flag.releaseUnless(coverVisible())
        onPauseOrDispose { }
    }
}

/**
 * App Lock's Recents protection for the Activity's content: releases [flag] when the lock cover clears, and turns the
 * Recents task snapshot off while App Lock is enabled ([applyRecentsScreenshotPolicy]). Composition re-applies the
 * snapshot policy before the first frame and whenever the setting changes.
 */
@Suppress("FunctionNaming")
@Composable
internal fun AppLockRecentsProtection(
    flag: AppLockBackgroundSecureFlag,
    appLock: AppLockController,
) {
    AppLockBackgroundSecureFlagRelease(flag) { appLock.screenVisible }
    val activity = LocalActivity.current
    val required = appLock.required
    SideEffect { activity?.applyRecentsScreenshotPolicy(required) }
}

/**
 * Keeps the Recents task snapshot free of conversation content under App Lock without holding `FLAG_SECURE` in the
 * foreground, so deliberate screenshots stay allowed. On API 33+ the platform skips the snapshot outright, which
 * covers launchers that request it before the transition and before [AppLockBackgroundSecureFlag] can act.
 *
 * On API 30-32 no such switch exists, so the pause and stop `FLAG_SECURE` reference above is the only protection
 * there. A launcher that snapshots earlier than `onPause` can still capture content on those versions.
 */
internal fun applyRecentsScreenshotPolicy(
    appLockRequired: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
    setRecentsScreenshotEnabled: (Boolean) -> Unit,
) {
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(!appLockRequired)
}

internal fun Activity.applyRecentsScreenshotPolicy(appLockRequired: Boolean) =
    applyRecentsScreenshotPolicy(appLockRequired) { enabled ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) setRecentsScreenshotEnabled(enabled)
    }
