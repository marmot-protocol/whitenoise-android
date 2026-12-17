package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusedMessageTerminalActionsTest {
    @Test
    fun clickWaitsForTerminalCloseBeforeActivating() {
        val events = mutableListOf<String>()
        var afterExit: (() -> Unit)? = null
        val action = FocusedMessageAction("Reply", null, true, false, {}, { events += "activate" })
        val terminal = action.withTerminalCallbacks { afterExit = it }

        terminal.onClick()

        assertEquals(emptyList<String>(), events)
        afterExit!!()
        assertEquals(listOf("activate"), events)
        assertNull(terminal.onClickAt)
        assertEquals(action.label, terminal.label)
        assertEquals(action.enabled, terminal.enabled)
    }

    @Test
    fun locatedClickRetainsItsOriginUntilExitCompletes() {
        var afterExit: (() -> Unit)? = null
        var received: Rect? = null
        val origin = Rect(1f, 2f, 3f, 4f)
        val action =
            FocusedMessageAction("React", null, true, false, {}, {}, onClickAt = { received = it })
        val terminal = action.withTerminalCallbacks { afterExit = it }

        terminal.onClickAt!!(origin)

        assertNull(received)
        afterExit!!()
        assertEquals(origin, received)
    }

    @Test
    fun pickerHandoffRetainsMenuForBothActivationPaths() {
        var closeCalls = 0
        var clicks = 0
        var received: Rect? = null
        val origin = Rect(1f, 2f, 3f, 4f)
        val action =
            FocusedMessageAction(
                "Forward",
                null,
                true,
                false,
                {},
                { clicks++ },
                onClickAt = { received = it },
                dismissBeforeActivation = false,
            ).withTerminalCallbacks { closeCalls++ }

        action.onClick()
        action.onClickAt!!(origin)

        assertEquals(1, clicks)
        assertEquals(origin, received)
        assertEquals(0, closeCalls)
    }

    @Test
    fun handoffBeforeDismissRunsImmediatelyAndFallsBackWhenDeclined() {
        val preview = Rect(10f, 20f, 110f, 80f)
        var capturedPreview: Rect? = null
        var handoffClosed = 0
        var fallbackClicks = 0
        var normalClose = 0
        val accepted =
            FocusedMessageAction(
                "Edit",
                null,
                true,
                false,
                {},
                { fallbackClicks++ },
                handoffBeforeDismiss = {
                    capturedPreview = it
                    true
                },
            ).withTerminalCallbacks(
                close = {
                    normalClose++
                    it()
                },
                handoffPreview = { preview },
                onHandoff = { handoffClosed++ },
            )
        accepted.onClick()
        assertEquals(preview, capturedPreview)
        assertEquals(1, handoffClosed)
        assertEquals(0, fallbackClicks)
        assertEquals(0, normalClose)

        val declined =
            FocusedMessageAction(
                "Edit",
                null,
                true,
                false,
                {},
                { fallbackClicks++ },
                handoffBeforeDismiss = { false },
            ).withTerminalCallbacks(
                close = {
                    normalClose++
                    it()
                },
                handoffPreview = { preview },
                onHandoff = { handoffClosed++ },
            )
        declined.onClick()
        assertEquals(1, handoffClosed)
        assertEquals(1, fallbackClicks)
        assertEquals(1, normalClose)
    }
}
