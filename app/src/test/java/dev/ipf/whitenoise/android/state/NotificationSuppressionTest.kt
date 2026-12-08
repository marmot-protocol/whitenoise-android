package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #821: task removal clears the remembered active conversation; ordinary background/foreground keeps it. */
class NotificationSuppressionTest {
    @Test
    fun foregroundWithOpenChatSuppressesThatChat() {
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "group-a", accountRef = "account-a")
        assertTrue(state.inForeground)
        assertEquals("group-a", state.activeConversationGroupIdHex)
        assertEquals("account-a", state.activeConversationAccountRef)
    }

    @Test
    fun backgroundingKeepsTheOpenConversationButDisablesForegroundSuppression() {
        // Open chat A in the foreground, then background (press home / overview).
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "group-a", accountRef = "account-a")
                .onBackground()

        // Backgrounding gates suppression but keeps the chat identity to resume on the same Activity.
        assertFalse(state.inForeground)
        assertEquals("group-a", state.activeConversationGroupIdHex)
        assertEquals("account-a", state.activeConversationAccountRef)
    }

    @Test
    fun taskRemovedClearsEverythingEvenIfStopNeverRan() {
        // Swipe-away with a foreground service alive: onStop may not have run before onTaskRemoved.
        val state =
            NotificationSuppression(
                inForeground = true,
                activeConversationGroupIdHex = "group-a",
                activeConversationAccountRef = "account-a",
            ).onTaskRemoved()
        assertFalse(state.inForeground)
        assertNull(state.activeConversationGroupIdHex)
        assertNull(state.activeConversationAccountRef)
    }

    @Test
    fun closingTheConversationKeepsForegroundButClearsTheChat() {
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "group-a", accountRef = "account-a")
                .onActiveConversation(groupIdHex = null, accountRef = null)

        // Returning to the chat list clears the active chat but stays foreground.
        assertTrue(state.inForeground)
        assertNull(state.activeConversationGroupIdHex)
        assertNull(state.activeConversationAccountRef)
    }

    @Test
    fun returningToForegroundResumesTheStillOpenChat() {
        // Keep the chat identity across stop/start so suppression resumes without a re-run effect.
        val state =
            NotificationSuppression()
                .onForeground()
                .onActiveConversation(groupIdHex = "group-a", accountRef = "account-a")
                .onBackground()
                .onForeground()
        assertTrue(state.inForeground)
        assertEquals("group-a", state.activeConversationGroupIdHex)
        assertEquals("account-a", state.activeConversationAccountRef)
    }
}
