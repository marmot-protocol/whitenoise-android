@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.common

import android.os.Build
import android.view.KeyboardShortcutGroup
import android.view.Menu
import android.view.MotionEvent
import android.view.Window
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.R
import java.util.WeakHashMap

/** A full-window protected dialog's snackbar belongs below the dialog's own toolbar. */
internal val LocalDialogInputSnackbar = staticCompositionLocalOf<SnackbarHostState?> { null }

/** Protects a dialog's own window against overlays and obscured touches, hosting its warning below [title]. */
@Composable
internal fun ProtectedDialogTitle(title: @Composable () -> Unit) {
    ProtectDialogInput { snackbar ->
        Column {
            title()
            WhiteNoiseSnackbarHost(snackbar)
        }
    }
}

/** Keeps overlays away from a sensitive dialog or screen window and rejects obscured gestures. */
@Composable
internal fun ProtectDialogInput(content: @Composable (SnackbarHostState) -> Unit) {
    val context = LocalContext.current
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: context.activity()?.window
    var blockedTouches by remember(window) { mutableIntStateOf(0) }
    val snackbar = remember(window) { SnackbarHostState() }
    DisposableEffect(window) {
        val release = window?.retainInputProtection { blockedTouches += 1 }
        onDispose { release?.invoke() }
    }
    if (blockedTouches > 0) {
        val message = stringResource(R.string.link_touch_blocked)
        LaunchedEffect(snackbar, message, blockedTouches) {
            if (snackbar.currentSnackbarData == null) {
                snackbar.showSnackbar(message)
            }
        }
    }
    CompositionLocalProvider(LocalDialogInputSnackbar provides snackbar) { content(snackbar) }
}

private class WindowInputProtectionState(
    val original: Window.Callback,
    val guard: ObscuredTouchGuard,
    val listeners: MutableList<() -> Unit>,
)

private val windowInputProtections = WeakHashMap<Window, WindowInputProtectionState>()

/** Reference-counts overlay hiding and obscured-touch rejection per [Window] so nested surfaces never strip them. */
private fun Window.retainInputProtection(onObscured: () -> Unit): (() -> Unit)? =
    synchronized(windowInputProtections) {
        val existing = windowInputProtections[this]
        when {
            existing != null -> {
                existing.listeners.add(onObscured)
                ({ releaseInputProtection(onObscured) })
            }
            callback == null -> null
            else -> {
                val original = checkNotNull(callback)
                val listeners = mutableListOf(onObscured)
                val guard =
                    ObscuredTouchGuard(original) {
                        synchronized(windowInputProtections) {
                            listeners.lastOrNull()
                        }?.invoke()
                    }
                windowInputProtections[this] = WindowInputProtectionState(original, guard, listeners)
                callback = guard
                setHideOverlayWindowsSafely(true)
                ({ releaseInputProtection(onObscured) })
            }
        }
    }

private fun Window.releaseInputProtection(onObscured: () -> Unit) {
    synchronized(windowInputProtections) {
        val existing = windowInputProtections[this] ?: return
        existing.listeners.remove(onObscured)
        if (existing.listeners.isEmpty()) {
            windowInputProtections.remove(this)
            if (callback === existing.guard) {
                callback = existing.original
                setHideOverlayWindowsSafely(false)
            }
        }
    }
}

/** Enables or clears non-system overlay hiding on API 31+, tolerating environments without the permission. */
private fun Window.setHideOverlayWindowsSafely(hide: Boolean) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        try {
            setHideOverlayWindows(hide)
        } catch (_: SecurityException) {
            // Robolectric unit tests may not grant HIDE_OVERLAY_WINDOWS; real installs declare it.
        }
    }
}

/**
 * Rejects obscured touch gestures before forwarding to [delegate]. Java default methods on [Window.Callback] are
 * forwarded explicitly because Kotlin delegation skips them (see `HardwareShortcutWindowCallback`).
 */
internal class ObscuredTouchGuard(
    private val delegate: Window.Callback,
    private val onObscured: () -> Unit,
) : Window.Callback by delegate {
    private var blocked = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val isDown = event.actionMasked == MotionEvent.ACTION_DOWN
        if (isDown) blocked = false
        if (blocked) return true
        val obscuredFlags = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        return if (event.flags and obscuredFlags == 0) {
            delegate.dispatchTouchEvent(event)
        } else {
            blocked = true
            onObscured()
            if (!isDown) {
                val cancel = MotionEvent.obtain(event)
                try {
                    cancel.action = MotionEvent.ACTION_CANCEL
                    delegate.dispatchTouchEvent(cancel)
                } finally {
                    cancel.recycle()
                }
            }
            true
        }
    }

    override fun onProvideKeyboardShortcuts(
        data: MutableList<KeyboardShortcutGroup>?,
        menu: Menu?,
        deviceId: Int,
    ) = delegate.onProvideKeyboardShortcuts(data, menu, deviceId)

    override fun onPointerCaptureChanged(hasCapture: Boolean) = delegate.onPointerCaptureChanged(hasCapture)
}
