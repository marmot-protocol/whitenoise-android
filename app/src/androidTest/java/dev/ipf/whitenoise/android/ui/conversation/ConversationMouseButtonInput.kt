package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.compose.ui.geometry.Offset

/** Sends the touchpad button sequence through the window without injecting an intervening MOVE. */
internal fun dispatchStationarySecondaryClick(
    window: Window,
    point: Offset,
    chord: Boolean,
) {
    val callback = window.callback
    val downTime = SystemClock.uptimeMillis()
    val secondary = MotionEvent.BUTTON_SECONDARY

    fun dispatch(
        action: Int,
        buttons: Int,
    ) {
        val properties =
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        val coordinates =
            MotionEvent.PointerCoords().apply {
                x = point.x
                y = point.y
                pressure = if (buttons == 0) 0f else 1f
            }
        val event =
            MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                1,
                arrayOf(properties),
                arrayOf(coordinates),
                0,
                buttons,
                1f,
                1f,
                0,
                0,
                InputDevice.SOURCE_MOUSE,
                0,
            )
        try {
            when (action) {
                MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE ->
                    callback.dispatchGenericMotionEvent(event)
                else -> callback.dispatchTouchEvent(event)
            }
        } finally {
            event.recycle()
        }
    }

    dispatch(MotionEvent.ACTION_DOWN, secondary)
    dispatch(MotionEvent.ACTION_BUTTON_PRESS, secondary)
    if (chord) {
        dispatch(MotionEvent.ACTION_BUTTON_PRESS, secondary or MotionEvent.BUTTON_PRIMARY)
        dispatch(MotionEvent.ACTION_BUTTON_RELEASE, secondary)
    }
    dispatch(MotionEvent.ACTION_BUTTON_RELEASE, 0)
    dispatch(MotionEvent.ACTION_UP, 0)
}
