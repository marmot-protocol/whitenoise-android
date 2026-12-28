package dev.ipf.whitenoise.android.ui.keyboard

import android.view.InputDevice
import android.view.MotionEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers the native button stream independently of Compose movement. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MouseButtonChordsTest {
    /** A second button press interrupts a tracked secondary press, including the wheel button. */
    @Test
    fun matchingTwoButtonPressInterruptsSecondaryClick() {
        val chords = MouseButtonChords()
        val press = chords.beginSecondaryPress()

        chords.reportButtonEvent(buttons = MotionEvent.BUTTON_SECONDARY)
        chords.reportButtonEvent(action = MotionEvent.ACTION_BUTTON_RELEASE)
        assertFalse(press.interrupted)

        chords.reportButtonEvent()
        assertTrue(press.interrupted)

        val wheelChord = chords.beginSecondaryPress()
        chords.reportButtonEvent(buttons = MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY)
        assertTrue(wheelChord.interrupted)
    }

    /** A secondary press interrupts a pending primary hold. */
    @Test
    fun matchingSecondaryPressInterruptsPrimaryHold() {
        val chords = MouseButtonChords()
        val press = withMouseEvent(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_PRIMARY, 3, 100L, chords::begin)

        chords.reportButtonEvent(buttons = MotionEvent.BUTTON_PRIMARY)
        assertFalse(press.interrupted)
        chords.reportButtonEvent()
        assertTrue(press.interrupted)
    }

    /** A generic button event belongs to the tracked press only if both identity fields match. */
    @Test
    fun otherDeviceOrDownTimeDoesNotInterruptSecondaryClick() {
        val chords = MouseButtonChords()
        val press = chords.beginSecondaryPress()

        chords.reportButtonEvent(deviceId = 4)
        assertFalse(press.interrupted)
        chords.reportButtonEvent(downTime = 200L)
        assertFalse(press.interrupted)
    }

    /** An old gesture finishing must leave a replacement press available for its own chord. */
    @Test
    fun finishingOlderPressDoesNotClearNewerPress() {
        val chords = MouseButtonChords()
        val older = chords.beginSecondaryPress()
        val newer = chords.beginSecondaryPress(downTime = 200L)

        chords.finish(older)
        chords.reportButtonEvent(downTime = 200L)

        assertFalse(older.interrupted)
        assertTrue(newer.interrupted)
    }

    /** Creates the touch dispatch event that starts a tracked secondary press. */
    private fun MouseButtonChords.beginSecondaryPress(downTime: Long = 100L): MouseButtonChords.Press =
        withMouseEvent(MotionEvent.ACTION_DOWN, MotionEvent.BUTTON_SECONDARY, 3, downTime, ::begin)

    /** Delivers a generic button event with a matching identity by default. */
    private fun MouseButtonChords.reportButtonEvent(
        action: Int = MotionEvent.ACTION_BUTTON_PRESS,
        buttons: Int = MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY,
        deviceId: Int = 3,
        downTime: Long = 100L,
    ) = withMouseEvent(action, buttons, deviceId, downTime, ::observe)

    /** Builds and recycles the Android event while keeping its native identity and button state. */
    private inline fun <T> withMouseEvent(
        action: Int,
        buttons: Int,
        deviceId: Int,
        downTime: Long,
        handle: (MotionEvent) -> T,
    ): T {
        val pointer =
            MotionEvent.PointerProperties().apply {
                id = 0
                toolType = MotionEvent.TOOL_TYPE_MOUSE
            }
        val event =
            MotionEvent.obtain(
                downTime,
                downTime + 1,
                action,
                1,
                arrayOf(pointer),
                arrayOf(MotionEvent.PointerCoords()),
                0,
                buttons,
                1f,
                1f,
                deviceId,
                0,
                InputDevice.SOURCE_MOUSE,
                0,
            )
        try {
            return handle(event)
        } finally {
            event.recycle()
        }
    }
}
