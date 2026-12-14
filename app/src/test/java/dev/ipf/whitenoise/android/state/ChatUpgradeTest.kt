package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.conversation.conversationControllerComposerGate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Verifies that successor discovery, presentation, and preferences never cross an account boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeTest {
    private val owners = InviteAcceptanceOwnerFixtures()
    private val previousId = "aa11"
    private val currentId = "bb22"
    private val original = InviteAcceptanceTestData.group(false, null).copy(groupIdHex = previousId)
    private val successor = original.copy(groupIdHex = currentId)
    private val retired =
        original.copy(
            reinitialized = true,
            successorGroupIdHex = currentId,
            successorStatus = ReInitSuccessorStatusFfi.NOT_RECEIVED,
        )

    /** Dispose conversation and chat-list subscriptions between scenarios. */
    @After
    fun release() = owners.release()

    /** A hint is insufficient, a verified old-id read moves preferences once, and newer choices win. */
    @Test
    fun preferencesMoveOnlyWhenNativeReadsReturnTheSuccessor() =
        runTest {
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            val channel = NotificationChannelSpec.REACTIONS
            val alerts = app.conversationAlertPreferences
            val modes = app.chatMutePreferences
            modes.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            modes.setMode(OTHER_ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            alerts.setEnabled(ACCOUNT, previousId, channel, false)
            alerts.setEnabled(ACCOUNT, previousId, NotificationChannelSpec.MENTIONS, false)
            alerts.setEnabled(ACCOUNT, currentId, NotificationChannelSpec.MENTIONS, true)
            app.conversationVibrationPreferences.setPattern(ACCOUNT, previousId, ConversationVibrationPattern.SHORT)

            assertEquals(retired, chats.readChatUpgrade(previousId) { _, _ -> retired })
            assertNull(alerts.choice(ACCOUNT, currentId, channel))
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, currentId))
            assertEquals(successor, chats.readChatUpgrade(previousId) { _, _ -> successor })
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, modes.mode(ACCOUNT, currentId))
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, previousId))
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, modes.mode(OTHER_ACCOUNT, previousId))
            assertEquals(false, alerts.choice(ACCOUNT, currentId, channel))
            assertEquals(true, alerts.choice(ACCOUNT, currentId, NotificationChannelSpec.MENTIONS))
            assertNull(alerts.choice(ACCOUNT, previousId, channel))
            val pattern = app.conversationVibrationPreferences.pattern(ACCOUNT, currentId)
            assertEquals(ConversationVibrationPattern.SHORT, pattern)
            modes.setMode(ACCOUNT, currentId, ChatNotifyMode.ALL)
            chats.readChatUpgrade(previousId) { _, _ -> successor }
            assertEquals(ChatNotifyMode.ALL, modes.mode(ACCOUNT, currentId))
        }

    /** No screen or predecessor row survives this restart, only the category preference does. */
    @Test
    fun alertOnlyPreferenceMigratesAfterColdRestart() =
        runTest {
            val context = RuntimeEnvironment.getApplication().applicationContext
            val channel = NotificationChannelSpec.REACTIONS
            ConversationAlertPreferences(context).setEnabled(ACCOUNT, previousId, channel, false)
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            chats.groupRecordsById = mapOf(currentId to successor)
            val reads = mutableListOf<Pair<String, String>>()
            chats.upgrades.read = { owner, id ->
                reads += owner to id
                successor
            }
            chats.restoreChatUpgrades(emptyMap())
            assertEquals(listOf(ACCOUNT to previousId), reads)
            val restarted = ConversationAlertPreferences(context)
            assertEquals(setOf(currentId), restarted.groupIdsForAccount(ACCOUNT))
            assertEquals(false, restarted.choice(ACCOUNT, currentId, channel))
            assertNull(restarted.choice(ACCOUNT, previousId, channel))
        }

    /** The cached retirement has no successor id. Its live successor arrives during the first probe. */
    @Test
    fun streamedRetirementRetriesWithoutHintOrMountedConversation() {
        val app = appState()
        val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
        val cached = retired.copy(archived = true, successorGroupIdHex = null, successorStatus = null)
        val first = CompletableDeferred<Unit>()
        val reads = mutableListOf<String>()
        app.chatMutePreferences.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
        chats.upgrades.read = { _, id ->
            reads += id
            if (reads.size == 1) {
                first.await()
                cached
            } else {
                successor
            }
        }
        chats.foldGroup(original)
        chats.foldGroup(cached)
        awaitChatListCondition { reads.size == 1 }
        chats.foldGroup(cached)
        chats.foldGroup(successor)
        first.complete(Unit)
        awaitChatListCondition { chats.upgrades.verified[previousId] == currentId }
        chats.foldGroup(successor.copy(archived = true))
        chats.foldGroup(original.copy(groupIdHex = "cc33"))
        assertEquals(listOf(previousId, previousId), reads)
        assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(ACCOUNT, currentId))
    }

    /** No UI controller exists for this signed-in account when its first post arrives. */
    @Test
    fun headlessPostMigratesInactiveAccountAndCoalescesFurtherPostsUntilChoicesChange() =
        runTest {
            val app = appState()
            val reads = mutableListOf<Pair<String, String>>()
            val resolve: suspend (String, String) -> String? = { owner, id ->
                reads += owner to id
                currentId
            }
            app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve)
            assertTrue(reads.isEmpty())
            app.chatMutePreferences.setMode(OTHER_ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            val first = async { app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve) }
            val second = async { app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve) }
            first.await()
            second.await()
            assertEquals(listOf(OTHER_ACCOUNT to previousId), reads)
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(OTHER_ACCOUNT, currentId))
            assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(ACCOUNT, currentId))
            val channel = NotificationChannelSpec.MENTIONS
            app.conversationAlertPreferences.setEnabled(OTHER_ACCOUNT, previousId, channel, false)
            app.prepareChatPreferences(OTHER_ACCOUNT, currentId, resolve)
            assertEquals(false, app.conversationAlertPreferences.choice(OTHER_ACCOUNT, currentId, channel))
            assertEquals(2, reads.size)
        }

    /** Stale results are inert even if the replacement account happens to have the same group ids. */
    @Test
    fun clearedChatListCannotMovePreferences() =
        runTest {
            val app = appState()
            val chats = owners.track(ChatsController(app, ACCOUNT) { _, _ -> emptyList() })
            app.chatMutePreferences.setMode(ACCOUNT, previousId, ChatNotifyMode.MENTIONS_ONLY)
            val result =
                chats.readChatUpgrade(previousId) { _, _ ->
                    chats.onCleared()
                    successor
                }
            assertNull(result)
            assertEquals(ChatNotifyMode.ALL, app.chatMutePreferences.mode(ACCOUNT, currentId))
        }

    /** Neither a stale roster nor a delayed success can reactivate an already retired chat. */
    @Test
    fun retirementBlocksSendsAndDismissalDoesNotReviveMembership() =
        runTest {
            val controller = owners.track(ConversationController(appState(), retired))
            controller.applyGroupStateForTest(original)
            assertFalse(controller.canSendMessages)
            assertNull(controller.textSendAccount("hello", "hello"))
            assertFalse(controller.withMutationLockResult(false) { true })
            assertEquals(ComposerGate.DISBANDED, conversationControllerComposerGate(controller, 0L))
            var calls = 0
            controller.dismissMissingSuccessor(retired) { owner, id ->
                calls++
                assertEquals(ACCOUNT, owner)
                assertEquals(previousId, id)
            }
            controller.applyGroupStateForTest(retired)
            controller.dismissMissingSuccessor(retired) { _, _ -> calls++ }
            assertEquals(1, calls)
            assertEquals(ReInitSuccessorStatusFfi.DISMISSED, controller.group.successorStatus)
            assertTrue(controller.group.reinitialized)
        }

    /** A replacement selected while MDK was working keeps its own lifecycle and composer. */
    @Test
    fun dismissalCannotMutateTheJoinedSuccessor() =
        runTest {
            val controller = owners.track(ConversationController(appState(), retired))
            controller.dismissMissingSuccessor(retired) { _, _ -> controller.applyGroupStateForTest(successor) }
            assertEquals(currentId, controller.group.groupIdHex)
            assertFalse(controller.group.isRetired)
            assertNull(controller.group.successorStatus)
        }
}
