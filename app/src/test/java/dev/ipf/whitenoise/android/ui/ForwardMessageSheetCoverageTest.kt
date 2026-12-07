package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.ui.conversation.messages.confirmForwardTargets
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForwardMessageSheetCoverageTest {
    @Test
    fun acceptedForwardStartsInAppScopeAndDismissesPickerImmediately() {
        var dismissed = false

        val accepted =
            confirmForwardTargets(
                targets = listOf("one", "two"),
                start = { it == listOf("one", "two") },
                dismiss = { dismissed = true },
            )

        assertTrue(accepted)
        assertTrue(dismissed)
    }

    @Test
    fun rejectedForwardKeepsPickerOpen() {
        var dismissed = false

        val accepted =
            confirmForwardTargets(
                targets = listOf("one"),
                start = { false },
                dismiss = { dismissed = true },
            )

        assertFalse(accepted)
        assertFalse(dismissed)
    }
}
