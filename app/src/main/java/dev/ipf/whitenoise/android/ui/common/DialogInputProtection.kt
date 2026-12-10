@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.common

import android.os.Build
import android.view.MotionEvent
import android.view.Window
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogWindowProvider
import dev.ipf.whitenoise.android.R

/** A full-window protected dialog's snackbar belongs below the dialog's own toolbar. */
internal val LocalDialogInputSnackbar = staticCompositionLocalOf<SnackbarHostState?> { null }

/** Keeps overlays away from a sensitive dialog or screen window and rejects obscured gestures. */
@Composable
internal fun ProtectDialogInput(content: @Composable (SnackbarHostState) -> Unit) {
    val context = LocalContext.current
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: context.activity()?.window
    var obscured by remember(window) { mutableStateOf(false) }
    val snackbar = remember(window) { SnackbarHostState() }
    DisposableEffect(window) {
        val original = window?.callback
        val guarded = original?.let { ObscuredTouchGuard(it) { obscured = true } }
        if (window != null && guarded != null) {
            window.callback = guarded
            window.setHideOverlayWindowsSafely(true)
        }
        onDispose {
            if (window != null && window.callback === guarded) {
                window.callback = original
                window.setHideOverlayWindowsSafely(false)
            }
        }
    }
    if (obscured) {
        val message = stringResource(R.string.link_touch_blocked)
        LaunchedEffect(snackbar, message) { snackbar.showSnackbar(message) }
    }
    CompositionLocalProvider(LocalDialogInputSnackbar provides snackbar) { content(snackbar) }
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

private class ObscuredTouchGuard(
    private val delegate: Window.Callback,
    private val onObscured: () -> Unit,
) : Window.Callback by delegate {
    private var blocked = false
    private var warned = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val isDown = event.actionMasked == MotionEvent.ACTION_DOWN
        if (isDown) blocked = false
        if (blocked) return true
        val obscuredFlags = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        return if (event.flags and obscuredFlags == 0) {
            delegate.dispatchTouchEvent(event)
        } else {
            blocked = true
            if (!warned) {
                warned = true
                onObscured()
            }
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
}
