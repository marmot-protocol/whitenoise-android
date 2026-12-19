package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.DroppedChatSubscriptions
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.awaitWithoutAdvancingTime
import dev.ipf.whitenoise.android.state.ChatListReconnectFixtures.testChatsController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The frame mark a pin follow waits on after returning the chat list to its top (#3555). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ChatListReturnToTopFrameMarkTest {
    /**
     * A return to top that installs nothing itself — here MDK answers stale while a newer frame from the stream
     * still waits in the projection debounce — marks that live frame, so a pin follow waits for it instead of
     * snapping onto the older rows (#3555).
     */
    @Test
    fun returnToTopThatInstallsNothingMarksTheLiveFrameAwaitingPresentation() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            val windows = checkNotNull(controller.chatListWindows)
            val before = windows.frame().revision
            subscriptions.first.beforeCommand = { throw MarmotKitException.ChatWindowStale() }
            subscriptions.first.emitRows(listOf(group, pinned))
            awaitWithoutAdvancingTime { windows.frame().revision > before }
            var mark: ChatListFrameMark? = null
            val command = bindScope.launch { mark = controller.returnChatListToTopFrame(ChatListViewFfi.CHATS) }
            awaitWithoutAdvancingTime { command.isCompleted }
            val live = checkNotNull(mark) { "a live window must still give the follow a frame to wait for" }
            assertTrue(live.windows === windows)
            assertEquals(windows.frame().revision, live.revision)
            assertFalse("the debounced frame is not presented yet", controller.chatListFramePresented(live))
            awaitChatListCondition { controller.chatListFramePresented(live) }
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /**
     * A frame counts as presented once the projection shows it or a newer frame of the same window set, never
     * while nothing has been published; a replaced window set releases every waiter on the old one. A frame is
     * superseded only by a strictly newer one, so a stale return whose frame is already shown keeps waiting.
     */
    @Test
    fun framePresentedComparesRevisionsWithinOneWindowSet() {
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        controller.setChatListVisible(false)
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted }
            val windows = checkNotNull(controller.chatListWindows)
            val current = windows.frame().revision
            assertFalse(
                "nothing is presented while the list is hidden",
                controller.chatListFramePresented(ChatListFrameMark(windows, current)),
            )
            controller.setChatListVisible(true)
            awaitChatListCondition {
                controller.items.size == 2 &&
                    controller.chatListFramePresented(ChatListFrameMark(windows, windows.frame().revision))
            }
            val shown = windows.frame().revision
            assertTrue(controller.chatListFramePresented(ChatListFrameMark(windows, shown - 1)))
            assertFalse(controller.chatListFramePresented(ChatListFrameMark(windows, shown + 1)))
            assertTrue(
                "an older frame is superseded by the one shown",
                controller.chatListFrameSuperseded(ChatListFrameMark(windows, shown - 1)),
            )
            assertFalse(
                "the frame shown is presented but not superseded, so a stale retry must wait",
                controller.chatListFrameSuperseded(ChatListFrameMark(windows, shown)),
            )
            subscriptions.first.close()
            awaitChatListCondition { controller.chatListWindows.let { it != null && it !== windows } }
            assertTrue(
                "a replaced window set never shows the old frame, so its waiter is released",
                controller.chatListFramePresented(ChatListFrameMark(windows, shown + 1)),
            )
            assertTrue(
                "a replaced window set supersedes every frame of the old one",
                controller.chatListFrameSuperseded(ChatListFrameMark(windows, shown)),
            )
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    /** A head remains ready when a replacement outside the selected view has yet to publish. */
    @Test
    fun installedHeadWaitsForItsOwnProjectionAndIgnoresUnrelatedViewReplacements() {
        val chats = ChatListViewFfi.CHATS
        val archived = ChatListViewFfi.ARCHIVED
        val pinned = notificationChatListRow().copy(groupIdHex = "aa".repeat(32), pinned = true)
        val group = notificationChatListRow().copy(groupIdHex = "bb".repeat(32))
        val rows = listOf(pinned, group)
        val subscriptions = DroppedChatSubscriptions(pinned, group)
        val controller =
            testChatsController(chatListTestAppState(testRecoveryDiagnostics(), subscriptions.liveSubscriptions))
        val bindScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        bindScope.launch { controller.bind(ConversationTimelineTestIds.ACCOUNT_REF) }
        try {
            awaitChatListCondition { subscriptions.first.nextUpdateStarted.isCompleted && controller.items.size == 2 }
            val windows = checkNotNull(controller.chatListWindows)
            subscriptions.first.emitRows(rows, hasMoreBefore = true)
            awaitChatListCondition {
                windows.installed(chats)?.hasMoreBefore == true &&
                    controller.chatListFramePresented(ChatListFrameMark(windows, windows.currentRevision))
            }
            assertTrue(checkNotNull(controller.chatListHeadTarget(chats)).needsReturn)

            subscriptions.first.emitRows(rows)
            awaitWithoutAdvancingTime { windows.installed(chats)?.hasMoreBefore == false }
            val pending = checkNotNull(controller.chatListHeadTarget(chats))
            assertFalse(pending.needsReturn)
            assertNull(controller.chatListHeadReadiness(chats, pending.mark))
            awaitChatListCondition {
                controller.chatListHeadReadiness(chats, pending.mark) == ChatListHeadReadiness.Presented
            }
            assertNull(controller.chatListHeadTarget(chats))

            subscriptions.archived.emitRows(emptyList())
            awaitWithoutAdvancingTime { windows.installed(archived)?.sequence == 1uL }
            assertFalse(controller.chatListFramePresented(ChatListFrameMark(windows, windows.currentRevision)))
            assertEquals(ChatListHeadReadiness.Presented, controller.chatListHeadReadiness(chats, pending.mark))
        } finally {
            controller.onCleared()
            subscriptions.closeAll()
            bindScope.cancel()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
