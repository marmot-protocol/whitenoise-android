package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.audio.kotlinFunctionBody
import dev.ipf.whitenoise.android.conversationControllerSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression for issue #1251: scroll-driven mark-read must fold
 * [markTimelineMessageRead]'s returned [ChatListRowFfi] into the active
 * [ChatsController] so chat-list unread badges and reopen dividers clear
 * without relying on a posted OS notification.
 */
class MarkReadChatListProjectionTest {
    /**
     * Checks the visible-read entry point reaches MDK and folds successful rows independently of notification mute
     * state.
     */
    @Test
    fun markReadUpTo_foldsReturnedChatListRowIntoChatsController() {
        val source = conversationControllerSource()
        val entry = source.kotlinFunctionBody("markReadUpTo")
        val body = source.kotlinFunctionBody("submitVisibleReadUpTo")
        val fold = source.kotlinFunctionBody("foldVisibleReadRow")

        assertTrue("visible mark-read must reach the native command", "submitVisibleReadUpTo" in entry)
        assertTrue("successful mark-read must fold the returned row", "foldVisibleReadRow" in body)
        assertTrue(
            "markReadUpTo must apply markTimelineMessageRead's returned ChatListRowFfi to the chat list",
            "applyChatListRowFromMarkRead" in fold,
        )
        assertFalse(
            "mark-read projection refresh must not depend on mute state",
            "isMuted" in body || "chatMutePreferences" in body,
        )
    }

    private fun controllersSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/ConversationController.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing ConversationController.kt source file")

    private fun appStateSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppState.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppState.kt source file")

    private fun notificationReplySource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/state/AppStateNotificationReply.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/state/AppStateNotificationReply.kt"),
        ).firstOrNull { it.exists() }
            ?: error("Missing AppStateNotificationReply.kt source file")
}
