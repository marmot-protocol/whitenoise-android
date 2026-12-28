package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Window
import androidx.compose.ui.geometry.Offset

/** Sends the touchpad button sequence through the window without injecting an intervening MOVE. */
internal class StationaryMousePress(
    private val window: Window,
    private val point: Offset,
) {
    private var downTime = 0L
    private var buttons = 0

    /** Starts a stream on the first button and reports subsequent buttons as generic motion only. */
    fun press(button: Int) {
        val first = buttons == 0
        buttons = buttons or button
        if (first) {
            downTime = SystemClock.uptimeMillis()
            dispatch(MotionEvent.ACTION_DOWN)
        }
        dispatch(MotionEvent.ACTION_BUTTON_PRESS)
    }

    /** Android ends the touch stream only when the last button is released. */
    fun release(button: Int) {
        buttons = buttons and button.inv()
        dispatch(MotionEvent.ACTION_BUTTON_RELEASE)
        if (buttons == 0) dispatch(MotionEvent.ACTION_UP)
    }

    private fun dispatch(action: Int) {
        val callback = window.callback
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
}
