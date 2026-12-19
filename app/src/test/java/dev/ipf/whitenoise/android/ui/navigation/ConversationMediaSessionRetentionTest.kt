package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot
import dev.ipf.whitenoise.android.ui.conversation.conversationScrollKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Retained conversation ownership across account changes that occur before the shell recomposes. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class ConversationMediaSessionRetentionTest {
    /** Coalesced account switches retire the old media owner while keeping the visible route and scroll anchor. */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun coalescedAccountSwitchesReplaceTheConversationSession() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val accounts =
                listOf(activeAccount(), activeAccount().copy(label = SECOND_ACCOUNT_REF, accountIdHex = "b".repeat(64)))
            val state =
                UiOtherFixtures.appState(
                    ApplicationProvider.getApplicationContext<Context>(),
                    ACCOUNT_REF,
                    accounts = accounts,
                    accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                )
            val holder = MainShellStateHolder(state, SavedStateHandle(), MainShellProcessState(state))
            try {
                val chats = holder.chatsController(ACCOUNT_REF, state.runtimeGeneration)
                val selected =
                    ChatListItem(
                        group = conversationTimelineTestGroup(),
                        latest = null,
                        otherMemberAccount = null,
                        memberCount = 1,
                        memberSnapshot = null,
                    )
                holder.openForTest(selected)
                val scrollKey = conversationScrollKey(ACCOUNT_REF, selected.group.groupIdHex)
                val scroll =
                    ConversationScrollSnapshot(
                        firstVisibleItemIndex = 3,
                        firstVisibleItemScrollOffset = 11,
                        anchorItemId = "message:anchor",
                        anchorMessageIdHex = "anchor",
                    )
                holder.conversationScrollSnapshots[scrollKey] = scroll
                val old =
                    holder.conversationController(selected.group.groupIdHex, ACCOUNT_REF, state.runtimeGeneration, 0) {
                        ConversationController(state, selected.group)
                    }
                val preload = AccountSwitchPreloadPolicy.STARTUP_RESTORATION
                assertTrue(state.setActiveAccount(SECOND_ACCOUNT_REF, preloadPolicy = preload))
                assertTrue(state.setActiveAccount(ACCOUNT_REF, preloadPolicy = preload))
                assertSame(chats, holder.chatsController(ACCOUNT_REF, state.runtimeGeneration))
                val replacement =
                    holder.conversationController(selected.group.groupIdHex, ACCOUNT_REF, state.runtimeGeneration, 0) {
                        ConversationController(state, selected.group)
                    }
                assertNotSame(old, replacement)
                assertSame(selected, holder.selectedChat.value)
                assertEquals(scroll, holder.conversationScrollSnapshots[scrollKey])
            } finally {
                try {
                    holder.release()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /**
     * An unrelated media-session reset before activation replacement (`epoch + 2`) must not arm
     * early-open preservation: both the stale pinned controller and its pending capture file clear.
     */
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun extraMediaSessionResetBeforeActivationReplacementClearsPinnedControllerAndCaptures() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val context = ApplicationProvider.getApplicationContext<Context>()
            val state = twoAccountAppState(context)
            val process = MainShellProcessState(state)
            val captureFile = File.createTempFile("extra-reset-", ".jpg", context.cacheDir)
            try {
                val gen = state.runtimeGeneration
                process.chatsController(ACCOUNT_REF, gen)
                val group = conversationTimelineTestGroup()
                val open =
                    ConversationOpenContext(
                        pinnedAccountRef = SECOND_ACCOUNT_REF,
                        notificationRouteTraceRequestId = 99L,
                    )
                val item = ChatListItem(group, null, null, 2, null)
                val route = ShellRoute.Conversation(SECOND_ACCOUNT_REF, group.groupIdHex, open, item)
                process.shellNavigator.dispatch(ShellNavEvent.CommitNotificationRoute(route))
                val early =
                    process.conversationController(group.groupIdHex, SECOND_ACCOUNT_REF, gen, 0) {
                        ConversationController(state, group)
                    }
                val origin = "$SECOND_ACCOUNT_REF:${group.groupIdHex}"
                process.pendingCameraCaptureFiles.hold(captureFile, Uri.fromFile(captureFile), origin)
                state.switchMediaSessionForTest(null)
                state.switchMediaSessionForTest(SECOND_ACCOUNT_REF)
                process.chatsController(SECOND_ACCOUNT_REF, gen)
                val replacement =
                    process.conversationController(group.groupIdHex, SECOND_ACCOUNT_REF, gen, 0) {
                        ConversationController(state, group)
                    }
                assertNotSame(early, replacement)
                assertFalse("epoch + 2 before replacement must clear pending capture files", captureFile.exists())
            } finally {
                captureFile.delete()
                try {
                    process.release()
                } finally {
                    Dispatchers.resetMain()
                }
            }
        }

    /** Creates an app state with [ACCOUNT_REF] active and [SECOND_ACCOUNT_REF] available. */
    private fun twoAccountAppState(context: Context) =
        listOf(activeAccount(), activeAccount().copy(label = SECOND_ACCOUNT_REF, accountIdHex = "b".repeat(64)))
            .let { accounts ->
                UiOtherFixtures.appState(
                    context,
                    ACCOUNT_REF,
                    accounts = accounts,
                    accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                    draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                )
            }

    /** Builds a running local signer for the account-switch boundary. */
    private fun activeAccount() = UiOtherFixtures.account(ACCOUNT_REF, "a".repeat(64))

    private companion object {
        const val ACCOUNT_REF = "warm-resume-account"
        const val SECOND_ACCOUNT_REF = "second-account"
    }
}
