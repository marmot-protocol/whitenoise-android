package dev.ipf.whitenoise.android.ui.conversation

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

    @Test
    fun imeVisibleExitWaitsForInsetReleaseBeforeClearingFocusAndNavigating() {
        requestExit(imeIsOpen = true)
        assertEquals(listOf("hide-ime"), events)
        assertTrue(coordinator.awaitingImeDismiss)
        coordinator.onImeVisibilityChanged(
            imeIsOpen = false,
            clearComposerFocus = { events += "clear-focus" },
            navigate = { events += "navigate" },
        )
        assertEquals(listOf("hide-ime", "clear-focus", "navigate"), events)
        assertFalse(coordinator.awaitingImeDismiss)
    }

    @Test
    fun repeatedExitWithClosedImeRecoversWhenObserverMissesDismissEdge() {
        requestExit(imeIsOpen = true)
        requestExit(imeIsOpen = false, hide = "hide-ime-retry")
        assertEquals(listOf("hide-ime", "hide-ime-retry", "clear-focus", "navigate"), events)
        assertFalse(coordinator.awaitingImeDismiss)
    }

    @Test
    fun rapidRepeatedExitWhileImeIsOpenRetriesHideWithoutNavigating() {
        requestExit(imeIsOpen = true)
        requestExit(imeIsOpen = true, hide = "hide-ime-retry")
        assertEquals(listOf("hide-ime", "hide-ime-retry"), events)
        assertTrue(coordinator.awaitingImeDismiss)
    }

    @Test
    fun closedImeExitStillRequestsHideBeforeClearingFocusAndNavigating() {
        requestExit(imeIsOpen = false)
        assertEquals(listOf("hide-ime", "clear-focus", "navigate"), events)
    }

    @Test
    fun completedExitStartsFreshCycleForSameRetainedCoordinator() {
        repeat(2) { cycle -> requestExit(imeIsOpen = false, suffix = "-$cycle") }
        assertEquals(
            listOf("hide-ime-0", "clear-focus-0", "navigate-0", "hide-ime-1", "clear-focus-1", "navigate-1"),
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

    private fun sourceFile(name: String): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
            File("app/src/main/java/dev/ipf/whitenoise/android/ui/conversation/$name"),
        ).firstOrNull { it.exists() }
            ?: error("Missing conversation source file: $name")
}
