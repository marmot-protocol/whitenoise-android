package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.motionOwnerSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ConversationExitCoordinatorTest {
    private val events = mutableListOf<String>()
    private val coordinator = ConversationExitCoordinator()

    private fun requestExit(
        imeIsOpen: Boolean,
        hide: String = "hide-ime",
        suffix: String = "",
    ) = coordinator.requestExit(
        imeIsOpen = imeIsOpen,
        hideIme = { events += hide + suffix },
        clearComposerFocus = { events += "clear-focus$suffix" },
        navigate = { events += "navigate$suffix" },
    )

    /** Pressing Back with the IME open clears focus, hides the IME, and navigates immediately. */
    @Test
    fun imeVisibleExitClearsFocusHidesImeAndNavigatesImmediately() {
        requestExit(imeIsOpen = true)
        assertEquals(listOf("clear-focus", "hide-ime", "navigate"), events)
    }

    /** Re-entrant exit requests inside navigate are ignored until the active exit returns. */
    @Test
    fun reentrantExitDuringNavigateIsIgnored() {
        coordinator.requestExit(
            imeIsOpen = true,
            hideIme = { events += "hide-ime" },
            clearComposerFocus = { events += "clear-focus" },
            navigate = {
                events += "navigate"
                requestExit(imeIsOpen = true, suffix = "-reentrant")
            },
        )
        assertEquals(listOf("clear-focus", "hide-ime", "navigate"), events)
    }

    /** Exiting with a closed IME still clears focus, requests hide, and navigates immediately. */
    @Test
    fun closedImeExitStillClearsFocusRequestsHideAndNavigatesImmediately() {
        requestExit(imeIsOpen = false)
        assertEquals(listOf("clear-focus", "hide-ime", "navigate"), events)
    }

    /** Completing an exit resets the re-entrancy guard for subsequent exits on the same coordinator. */
    @Test
    fun completedExitStartsFreshCycleForSameRetainedCoordinator() {
        repeat(2) { cycle -> requestExit(imeIsOpen = true, suffix = "-$cycle") }
        assertEquals(
            listOf("clear-focus-0", "hide-ime-0", "navigate-0", "clear-focus-1", "hide-ime-1", "navigate-1"),
            events,
        )
    }

    @Test
    fun conversationScreenRoutesEveryListExitThroughTheCoordinator() {
        val screen = sourceFile("ConversationScreen.kt").motionOwnerSource()
        assertTrue(screen.contains("val exitConversation ="))
        assertTrue(screen.contains("rememberConversationExitHandler("))
        assertTrue(screen.contains("ConversationTopBar("))
        assertTrue(screen.contains("exitConversation = exitConversation"))
        assertTrue(screen.contains("onBack = input.exitConversation"))
        assertTrue(screen.contains("ConversationBackAction.NAVIGATE_UP -> exitConversation()"))
        assertTrue(screen.contains("onLeft = exitConversation"))
        listOf(
            "ConversationBackAction.NAVIGATE_UP -> onBack()",
            "onLeft = onBack",
            "IconButton(onClick = onBack)",
            "if (controller.declineInvite()) onBack()",
            "if (controller.leaveGroup()) onBack()",
        ).forEach { bypass ->
            assertFalse("Conversation list exit bypasses the coordinator: $bypass", screen.contains(bypass))
        }
    }

    private fun sourceFile(name: String): File = mainSourceFile("ui/conversation/$name")
}
