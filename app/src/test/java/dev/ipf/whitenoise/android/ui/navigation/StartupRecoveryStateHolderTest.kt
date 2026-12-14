package dev.ipf.whitenoise.android.ui.navigation

import android.content.Context
import android.os.Looper
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.AccountSwitchLocalSnapshot
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** Cold projection failure must retain its owner and route without admitting the protected shell. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en")
class StartupRecoveryStateHolderTest {
    /** Recovery keeps one unfinished controller while account/runtime fences and protected-shell gates hold. */
    @Test fun initialLoadFailureIsRecoverableWithoutGrantingASnapshotOrDroppingTheSavedRoute() {
        val state = appState()
        state.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> throw IllegalStateException("synthetic initial read failure") },
                openChats = { _, _ -> error("Window failure must precede the paired stream") },
            )
        val savedState =
            SavedStateHandle(
                mapOf("main_shell_selected_account_ref" to ACCOUNT_REF, "main_shell_selected_group_id" to GROUP_ID),
            )
        val holder = MainShellStateHolder(state, savedState)
        val controller = holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            scope.launch { controller.bind(ACCOUNT_REF) }
            repeat(100) {
                if (controller.error == null) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20))
            }
            assertNotNull(controller.error)
            holder.restoreConversationIfReady(controller, ACCOUNT_REF)
            assertSame(controller, holder.startupRecoveryController(ACCOUNT_REF, runtimeGeneration = 4))
            assertFalse(holder.localProjectionAvailable(ACCOUNT_REF, runtimeGeneration = 4))
            assertFalse(holder.firstUsefulFrameReady(AppPhase.Ready, ACCOUNT_REF, 4, appLockScreenVisible = false))
            assertNull(holder.startupRecoveryController("another-account", runtimeGeneration = 4))
            assertNull(holder.startupRecoveryController(ACCOUNT_REF, runtimeGeneration = 5))
            assertTrue(holder.hasSavedConversationRoute)
            assertNull(holder.selectedChat.value)
            assertEquals(GROUP_ID, savedState.get<String>("main_shell_selected_group_id"))
            assertSame(controller, holder.chatsController(ACCOUNT_REF, runtimeGeneration = 4))
        } finally {
            holder.release()
            scope.cancel()
        }
    }

    /** A predecessor can disappear from the saved route's account while the process is stopped. */
    @Test
    fun processRestorationOpensOnlyTheVerifiedSuccessorOfTheSavedRoute() =
        runTest {
            val state = appState()
            val savedState =
                SavedStateHandle(
                    mapOf("main_shell_selected_account_ref" to ACCOUNT_REF, "main_shell_selected_group_id" to GROUP_ID),
                )
            val holder = MainShellStateHolder(state, savedState)
            val successor = "2".repeat(64)
            val snapshot =
                AccountSwitchLocalSnapshot(
                    accountRef = ACCOUNT_REF,
                    activeAccountIdHex = "a".repeat(64),
                    rows = listOf(UiOtherFixtures.chatListRow(successor, "New group")),
                    groups = emptyList(),
                    memberIds = emptyList(),
                    profiles = emptyList(),
                )
            val chats = ChatsController(state, ACCOUNT_REF, initialLocalSnapshot = snapshot) { _, _ -> emptyList() }
            try {
                val reads = mutableListOf<Pair<String, String>>()
                chats.upgrades.read = { owner, id ->
                    reads += owner to id
                    chats.items.single().group
                }
                val missing = holder.restoreConversationIfReady(chats, ACCOUNT_REF)
                assertNull(holder.selectedChat.value)
                holder.resolveSavedUpgrade(chats, ACCOUNT_REF, checkNotNull(missing))
                assertEquals(listOf(ACCOUNT_REF to GROUP_ID), reads)
                assertEquals(successor, holder.selectedChat.value?.id)
                holder.persistConversationRoute(ACCOUNT_REF)
                assertEquals(successor, savedState.get<String>("main_shell_selected_group_id"))
            } finally {
                holder.release()
                chats.onCleared()
            }
        }

    /** Uses the common empty draft fixture so only chat-projection ownership is exercised. */
    private fun appState(): WhiteNoiseAppState =
        UiOtherFixtures.appState(
            ApplicationProvider.getApplicationContext<Context>(),
            ACCOUNT_REF,
            accounts = listOf(UiOtherFixtures.account(ACCOUNT_REF, "a".repeat(64))),
            draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
        )

    private companion object {
        const val ACCOUNT_REF = "warm-resume-account"
        val GROUP_ID = "1".repeat(64)
    }
}
