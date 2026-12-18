package dev.ipf.whitenoise.android.ui.conversation

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderState
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.regex.Pattern

/** Check injection separately from the visible reset. UiDevice.pressBack also requires a window content event. */
private fun ConversationSendMotionDeviceTest.pressSelectionBack() {
    assertTrue("Could not inject Back", device.pressKeyCode(KeyEvent.KEYCODE_BACK))
}

/** Require the native text toolbar after the action popup closes, then clear the selection with Back. */
internal fun ConversationSendMotionDeviceTest.recordMessageSelection() {
    recordChat("selectMessageText", SendMotionTranscript()) { mark ->
        mark("hold")
        hold(By.textContains("Trail marker 58"))
        mark("more")
        node(By.text(context.getString(R.string.more_message_actions))).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        mark("selectText")
        node(By.text(context.getString(R.string.select_text))).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        val label = context.getString(android.R.string.copy)
        val toolbar = By.text(Pattern.compile(Pattern.quote(label), Pattern.CASE_INSENSITIVE))
        node(toolbar)
        mark("clear")
        pressSelectionBack()
        assertTrue(device.wait(Until.gone(toolbar), 5_000L))
        node(By.textContains("Trail marker 58"))
        SystemClock.sleep(SEND_SETTLE_MS)
    }
}

/** Route reader Copy into memory so both selection and reset are observable without changing the clipboard. */
internal fun ConversationSendMotionDeviceTest.recordReaderSelection() {
    val candidate = TextAttachmentCandidate("route.txt", "text/plain", TextAttachmentFormat.PlainText)
    val text = "Meet by the stone bridge"
    val state = TextAttachmentReaderState.Ready(TextAttachmentPreview(candidate, text))
    val copies = CopyOnWriteArrayList<String>()
    record("selectReaderText", content = {
        TextAttachmentReaderScreen(
            candidate = candidate,
            state = state,
            onDismiss = {},
            onRetry = {},
            onCopy = { copies.add(it) },
            onReadAloud = null,
            onOpenExternal = null,
            onSave = null,
            onShare = null,
        )
    }) { mark ->
        val body = By.text(text)
        node(body)
        SystemClock.sleep(SEND_SETTLE_MS)
        mark("selectWord")
        hold(body)
        // The description belongs to the icon inside the button. Tap its center in the reader's top bar.
        val copy = By.desc(context.getString(R.string.copy_text))
        node(copy).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        assertTrue(copies.single().length in 1 until text.length && text.contains(copies.single()))
        mark("reset")
        pressSelectionBack()
        SystemClock.sleep(SEND_SETTLE_MS)
        node(copy).click()
        SystemClock.sleep(SEND_SETTLE_MS)
        assertEquals(2, copies.size)
        assertEquals(text, copies.last())
    }
}

/** Cross the popup, scroll under a stationary finger, then reverse without starting a second gesture. */
internal fun ConversationSendMotionDeviceTest.recordRangeSelection() {
    val fixture = SendMotionTranscript()
    recordChat("rangeSelection", fixture) { mark ->
        val initial = fixture.visibleKeys()
        val origin = node(By.textContains("Trail marker 60")).visibleBounds
        val adjacent = node(By.textContains("Trail marker 59")).visibleBounds
        val transcript = node(By.res(PerformanceTestTags.CONVERSATION_TRANSCRIPT_VISIBLE)).visibleBounds
        val pointer = SelectionPointer(origin.exactCenterX(), origin.exactCenterY())
        mark("longPress")
        pointer.press {
            mark("handoff")
            pointer.move(adjacent.exactCenterY(), 8)
            SystemClock.sleep(250L)
            scenario.scenario.onActivity { assertEquals(2, fixture.surface.selectedMessages.size) }
            mark("edge")
            pointer.move(transcript.top + 10f * density, 32)
            SystemClock.sleep(450L)
            var extended = 0
            scenario.scenario.onActivity {
                val keys = fixture.surface.selectedMessages.keys
                assertTrue("Must select older rows beyond the initial viewport", keys.any { "msg:$it" !in initial })
                extended = keys.size
            }
            mark("reverse")
            pointer.move(transcript.exactCenterY(), 24)
            SystemClock.sleep(250L)
            scenario.scenario.onActivity { assertTrue(fixture.surface.selectedMessages.size in 1 until extended) }
            mark("release")
        }
        SystemClock.sleep(SEND_SETTLE_MS)
        scenario.scenario.onActivity { assertTrue(fixture.surface.hasSelectedMessages) }
        mark("exit")
        pressSelectionBack()
        SystemClock.sleep(SEND_SETTLE_MS)
        scenario.scenario.onActivity { assertTrue(fixture.surface.selectedMessages.isEmpty()) }
    }
}

/** Own exactly one touchscreen stream, including cancellation when an assertion fails mid-drag. */
private class SelectionPointer(
    private val x: Float,
    private var y: Float,
) {
    private val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    private val down = SystemClock.uptimeMillis()

    /** Wait past the long-press timeout and allow the separate popup window to settle. */
    fun press(gesture: () -> Unit) {
        inject(MotionEvent.ACTION_DOWN)
        var released = false
        try {
            SystemClock.sleep(1_500L)
            gesture()
            inject(MotionEvent.ACTION_UP)
            released = true
        } finally {
            if (!released) inject(MotionEvent.ACTION_CANCEL)
        }
    }

    /** Move at a fixed cadence while the app consumes its own display frames. */
    fun move(
        target: Float,
        steps: Int,
    ) {
        val start = y
        for (index in 1..steps) {
            SystemClock.sleep(12L)
            y = start + (target - start) * index / steps
            inject(MotionEvent.ACTION_MOVE)
        }
    }

    /** Keep the original down time through popup disposal and both directions of travel. */
    private fun inject(action: Int) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, action != MotionEvent.ACTION_MOVE))
        } finally {
            event.recycle()
        }
    }
}
