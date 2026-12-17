package dev.ipf.whitenoise.android.ui.common

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.LifecycleOwner
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph

internal tailrec fun Context.lifecycleOwner(): LifecycleOwner? =
    when (this) {
        is LifecycleOwner -> this
        is ContextWrapper -> baseContext.lifecycleOwner()
        else -> null
    }

// Compose's `LocalContext.current` is whatever the host wired in — often
// the Activity directly, but themed/wrapped contexts (test surfaces, custom
// theme wrappers) return a `ContextWrapper`. A direct `as? Activity` cast on
// those silently yields null, which for a FLAG_SECURE setter is the worst
// failure mode (looks like it works, doesn't). Walk the wrapper chain.
internal tailrec fun Context.activity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }

private class WindowSecureFlagState(
    var count: Int,
    val hadSecureFlagBeforeHold: Boolean,
)

private val windowSecureFlagStates = java.util.WeakHashMap<android.view.Window, WindowSecureFlagState>()

internal fun android.view.Window.retainSecureFlag(preserveExisting: Boolean = false) {
    synchronized(windowSecureFlagStates) {
        val existing = windowSecureFlagStates[this]
        if (existing != null) {
            existing.count += 1
            return
        }
        val alreadySecure =
            preserveExisting && (attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        windowSecureFlagStates[this] =
            WindowSecureFlagState(count = 1, hadSecureFlagBeforeHold = alreadySecure)
        if (!alreadySecure) {
            setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE,
            )
        }
    }
}

internal fun android.view.Window.releaseSecureFlag() {
    synchronized(windowSecureFlagStates) {
        val existing = windowSecureFlagStates[this] ?: return
        if (existing.count <= 1) {
            windowSecureFlagStates.remove(this)
            if (!existing.hadSecureFlagBeforeHold) {
                clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        } else {
            existing.count -= 1
        }
    }
}

/** False only on an inert top-level route underlay (e.g. Chats behind an opening Settings page). */
internal val LocalSettingsRouteLayerLive = compositionLocalOf { true }

/**
 * Applies or clears `FLAG_SECURE` on the host activity window for the duration
 * of this composition. `FLAG_SECURE` blocks the OS Recents/overview thumbnail,
 * screenshots, screen recording, and casting from capturing the window's
 * contents. Identity / secret-key surfaces call this unconditionally; chat
 * surfaces pass the user's screenshot preference so the setting applies live.
 */
@Composable
internal fun WindowSecureFlag(enabled: Boolean = true) {
    val context = LocalContext.current
    val view = LocalView.current
    // A route morph never keeps a picture of protected cards past the flag's release.
    // An inert top-level underlay still retains FLAG_SECURE on the Activity window,
    // without blocking the live unprotected Settings layer from recording its close frame.
    val morph = LocalSettingsCardMorph.current.takeIf { LocalSettingsRouteLayerLive.current }
    DisposableEffect(context, view, enabled) {
        val activityWindow = context.activity()?.window
        val dialogWindow = (view.parent as? DialogWindowProvider)?.window?.takeUnless { it === activityWindow }
        if (enabled) {
            activityWindow?.retainSecureFlag()
            // Preserve the dialog's own inherited/explicit secure policy when the last child hold disposes (#5130).
            dialogWindow?.retainSecureFlag(preserveExisting = true)
        }
        onDispose {
            // No symmetric restore for enabled=false: this is the shared
            // activity window, so each secure surface must assert the flag for
            // itself instead of resurrecting stale state when a permissive
            // chat surface leaves composition.
            if (enabled) {
                dialogWindow?.releaseSecureFlag()
                activityWindow?.releaseSecureFlag()
            }
        }
    }
    DisposableEffect(enabled, morph) {
        val releaseMorph = if (enabled) morph?.holdSecure() else null
        onDispose { releaseMorph?.invoke() }
    }
}

private class SecretSurfaceState(
    var count: Int,
    val previousAutofill: Int,
)

private val secretSurfaceRefCounts = java.util.WeakHashMap<View, SecretSurfaceState>()

/** Reference-counts autofill exclusion and API 34+ accessibility-data-sensitive protection on this host view. */
private fun View.retainSecretSurfaceProtection() {
    synchronized(secretSurfaceRefCounts) {
        val existing = secretSurfaceRefCounts[this]
        if (existing != null) {
            existing.count += 1
            return
        }
        secretSurfaceRefCounts[this] = SecretSurfaceState(count = 1, previousAutofill = importantForAutofill)
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // Android has no getter for the mode; nothing else in the app sets it, so AUTO is the value to restore.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_YES)
        }
    }
}

/** Releases one secret-surface protection hold and restores prior autofill/accessibility modes on the last hold. */
private fun View.releaseSecretSurfaceProtection() {
    synchronized(secretSurfaceRefCounts) {
        val existing = secretSurfaceRefCounts[this] ?: return
        if (existing.count <= 1) {
            secretSurfaceRefCounts.remove(this)
            importantForAutofill = existing.previousAutofill
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setAccessibilityDataSensitive(View.ACCESSIBILITY_DATA_SENSITIVE_AUTO)
            }
        } else {
            existing.count -= 1
        }
    }
}

/**
 * Keeps secret text on this surface away from services that do not need it. On API 34 and up the host view is marked
 * accessibility-data-sensitive, so only accessibility tools such as TalkBack read it (clearing semantics would silence
 * them too), and the view and its descendants are excluded from autofill so password managers never offer to save it.
 * Earlier versions have no accessibility switch and keep their behavior. Autofill returns to its previous value and
 * the accessibility mode to AUTO when the last nested protection on the view leaves composition. Both are set on the
 * Compose host's parent: the host view resets its own autofill importance when it attaches, and both settings apply
 * to every descendant.
 */
@Suppress("FunctionNaming")
@Composable
internal fun SecretSurfaceProtection() {
    val composeView = LocalView.current
    DisposableEffect(composeView) {
        val view = composeView.parent as? View ?: composeView
        view.retainSecretSurfaceProtection()
        onDispose { view.releaseSecretSurfaceProtection() }
    }
}

/** Applies both [WindowSecureFlag] and [SecretSurfaceProtection] for a secret-bearing surface. */
@Suppress("FunctionNaming")
@Composable
internal fun SecureSecretSurface() {
    WindowSecureFlag()
    SecretSurfaceProtection()
}
