package dev.ipf.whitenoise.android.ui.keyboard

import android.view.MotionEvent
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable

/** Supplies the mouse button observer owned by the active Activity window. */
@Composable
internal fun currentMouseButtonChords(): MouseButtonChords? {
    val callback = LocalActivity.current?.window?.callback
    return (callback as? HardwareShortcutWindowCallback)?.mouseButtonChords
}

/** Tracks a secondary press through the generic button events that bypass Compose pointer input. */
internal class MouseButtonChords {
    internal class Press(
        val deviceId: Int,
        val downTime: Long,
    ) {
        var interrupted = false
    }

    private var activePress: Press? = null

    /** Retains only the native identity of the press, since Android recycles the original event. */
    fun begin(down: MotionEvent): Press = Press(down.deviceId, down.downTime).also { activePress = it }

    /** Records when a generic press leaves primary and secondary down on the tracked pointer. */
    fun observe(event: MotionEvent) {
        val press = activePress ?: return
        if (event.actionMasked != MotionEvent.ACTION_BUTTON_PRESS) return
        if (event.deviceId != press.deviceId || event.downTime != press.downTime) return
        if (event.isButtonPressed(MotionEvent.BUTTON_PRIMARY) && event.isButtonPressed(MotionEvent.BUTTON_SECONDARY)) {
            press.interrupted = true
        }
    }

    /** Retires the press on release or cancellation without clearing a newer gesture. */
    fun finish(press: Press?) {
        if (activePress === press) activePress = null
    }
}
