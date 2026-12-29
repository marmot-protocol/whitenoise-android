package dev.ipf.whitenoise.android.ui.keyboard

import android.view.MotionEvent

/** Tracks a mouse press through the generic button events that bypass Compose pointer input. */
internal class MouseButtonChords {
    internal class Press(
        val deviceId: Int,
        val downTime: Long,
        val conflictingButtons: Int,
    ) {
        var interrupted = false
    }

    private var activePress: Press? = null

    /** Tracks secondary joining a primary hold, or any other button joining a secondary click. */
    fun begin(down: MotionEvent): Press {
        val conflicts =
            if (down.isButtonPressed(MotionEvent.BUTTON_PRIMARY)) {
                MotionEvent.BUTTON_SECONDARY
            } else {
                MotionEvent.BUTTON_SECONDARY.inv()
            }
        return Press(down.deviceId, down.downTime, conflicts).also { press ->
            press.interrupted = (down.buttonState and conflicts) != 0
            activePress = press
        }
    }

    /** Records when a conflicting button joins the tracked pointer. */
    fun observe(event: MotionEvent) {
        val press = activePress ?: return
        if (event.actionMasked != MotionEvent.ACTION_BUTTON_PRESS) return
        if (event.deviceId != press.deviceId || event.downTime != press.downTime) return
        if ((event.buttonState and press.conflictingButtons) != 0) {
            press.interrupted = true
        }
    }

    /** Retires the press on release or cancellation without clearing a newer gesture. */
    fun finish(press: Press?) {
        if (activePress === press) activePress = null
    }
}
