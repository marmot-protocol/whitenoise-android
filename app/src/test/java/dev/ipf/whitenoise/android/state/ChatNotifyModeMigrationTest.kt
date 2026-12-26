package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi.ALL
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Moves Android's stored All/Only-mentions choices into MDK's per-chat mode (#5283) through the production code. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatNotifyModeMigrationTest {
    /** Every account's mentions-only choice reaches MDK, and only then leaves the Android store. */
    @Test
    fun mentionsOnlyMovesToMdkForEveryAccount() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                state.chatMutePreferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
                state.chatMutePreferences.setNotifyForMode("bob", "group", ChatNotifyMode.MENTIONS_ONLY)
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("bob", "group"))
                assertTrue(state.chatMutePreferences.pendingModes().isEmpty())
                assertTrue(ChatMutePreferences(RuntimeEnvironment.getApplication()).pendingModes().isEmpty())
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** A failed write keeps the choice and its local effect, and the next launch finishes the move. */
    @Test
    fun failedMdkCallsKeepTheChoiceForTheNextLaunch() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                state.chatMutePreferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
                gateway.failWrites = true
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, state.chatMutePreferences.pendingMode("alice", "group"))
                assertFalse(state.shouldPostNotification(update(), engineMuted = false))
                gateway.failWrites = false
                state.migrateLegacyMutePreferences()
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertNull(state.chatMutePreferences.pendingMode("alice", "group"))
                assertEquals(1, gateway.writes)
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** A stored All moves to MDK as All and leaves the Android store. */
    @Test
    fun storedAllMovesToMdkAsAll() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                state.chatMutePreferences.setNotifyForMode("alice", "other", ChatNotifyMode.ALL)
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "other"))
                assertTrue(state.chatMutePreferences.pendingModes().isEmpty())
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** A mentions-only chat with a category turned on keeps notifying exactly as before once MDK owns the mode. */
    @Test
    fun enabledCategoryMovesToAllAndPinsTheOtherCategoriesOff() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val alerts = state.conversationAlertPreferences
                state.chatMutePreferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
                assertTrue(alerts.setEnabled("alice", "group", NotificationChannelSpec.GROUP_MESSAGES, true))
                val before = postedKinds(state)
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                assertEquals(false, alerts.choice("alice", "group", NotificationChannelSpec.REACTIONS))
                assertEquals(false, alerts.choice("alice", "group", NotificationChannelSpec.DIRECT_MESSAGES))
                assertNull(alerts.choice("alice", "group", NotificationChannelSpec.MENTIONS))
                assertEquals(before, postedKinds(state))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** Turning on a category in a mentions-only chat moves MDK to All so it stops dropping those messages. */
    @Test
    fun enablingACategoryInAMentionsOnlyChatMovesMdkToAll() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val alerts = state.conversationAlertPreferences
                val group = NotificationChannelSpec.GROUP_MESSAGES
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, state.conversationNotifyModeOrNull("alice", "group"))
                assertTrue(state.saveAlertChoice("alice", "group", group, true))
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                assertEquals(true, alerts.choice("alice", "group", group))
                assertEquals(false, alerts.choice("alice", "group", NotificationChannelSpec.REACTIONS))
                assertEquals(ChatNotifyMode.ALL, state.conversationNotifyModeOrNull("alice", "group"))
                assertEquals(1, state.chatMuteRepository.modeWrites.value.size)
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** A failed MDK mode write leaves the category off, so the switch never claims what MDK still drops. */
    @Test
    fun failedModeWriteLeavesTheCategoryOff() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                gateway.failWrites = true
                val group = NotificationChannelSpec.GROUP_MESSAGES
                assertFalse(state.saveAlertChoice("alice", "group", group, true))
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertNull(state.conversationAlertPreferences.choice("alice", "group", group))
                val writes = state.chatMuteRepository.modeWrites.value
                assertTrue(writes.isEmpty())
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** Turning a category on reads MDK's mode itself, so an unread or unreadable mode never skips the MDK write. */
    @Test
    fun categorySaveUsesMdksModeNotTheScreensGuess() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val reactions = NotificationChannelSpec.REACTIONS
                assertTrue(state.saveAlertChoice("alice", "group", reactions, true))
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                gateway.failReads = true
                val group = NotificationChannelSpec.GROUP_MESSAGES
                assertFalse(state.saveAlertChoice("alice", "group", group, true))
                assertEquals(false, state.conversationAlertPreferences.choice("alice", "group", group))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** After a confirmed write the screen can show the written mode even when its follow-up read fails. */
    @Test
    fun confirmedWriteIsRememberedForTheScreen() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(state.saveAlertChoice("alice", "group", NotificationChannelSpec.GROUP_MESSAGES, true))
                gateway.failReads = true
                assertNull(state.conversationNotifyModeOrNull("alice", "group"))
                assertEquals(ChatNotifyMode.ALL, state.lastWrittenNotifyMode("alice", "group"))
                assertNull(state.lastWrittenNotifyMode("alice", "other"))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /**
     * Leaving the Notifications page while MDK moves a migrated mentions-only chat to All still saves the category
     * the user turned on, so MDK never keeps All while that category stays off — the save belongs to the account,
     * not to the screen scope that started it.
     */
    @Test
    fun closingTheScreenDuringTheMdkWriteStillSavesTheCategory() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(state.conversationAlertPreferences.setEnabled("alice", "group", group, false))
                lateinit var screen: Job
                gateway.duringModeWrite = { screen.cancel() }
                state.joiningOwnedWork {
                    screen = launch { state.saveAlertChoice("alice", "group", group, true) }
                    screen.join()
                }
                assertTrue(screen.isCancelled)
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                assertEquals(true, state.conversationAlertPreferences.choice("alice", "group", group))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /**
     * When the category write fails after MDK took All, MDK goes back to direct mentions only, so the chat keeps the
     * mode it had and never alerts for what the user did not turn on, and the failure is reported without a screen.
     */
    @Test
    fun failedCategoryWriteRestoresOnlyMentions() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val commits = state.alertCommitSwitch()
                val alerts = state.installAlertPreferences(commits)
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(alerts.setEnabled("alice", "group", group, false))
                gateway.duringModeWrite = { commits.failing = true }
                assertFalse(state.saveAlertChoice("alice", "group", group, true))
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertEquals(false, alerts.choice("alice", "group", group))
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, state.conversationNotifyModeOrNull("alice", "group"))
                val reported = state.toast?.title as? AppText.Resource
                assertEquals(R.string.toast_notification_scope_update_failed, reported?.resId)
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /**
     * When the rollback after a failed category write fails too, MDK still holds All, so the mentions-only choice
     * goes back into the pending store on disk and the next launch's migration moves MDK back to direct mentions only.
     */
    @Test
    fun failedRollbackIsRetriedAtTheNextLaunch() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val commits = state.alertCommitSwitch()
                val alerts = state.installAlertPreferences(commits)
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(alerts.setEnabled("alice", "group", group, false))
                gateway.duringModeWrite = {
                    commits.failing = true
                    gateway.failWrites = true
                }
                assertFalse(state.saveAlertChoice("alice", "group", group, true))
                assertEquals(ALL, gateway.mode("alice", "group"))
                val onDisk = ChatMutePreferences(state.appContext)
                assertEquals(ChatNotifyMode.MENTIONS_ONLY, onDisk.pendingMode("alice", "group"))
                commits.failing = false
                gateway.failWrites = false
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertNull(state.chatMutePreferences.pendingMode("alice", "group"))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /**
     * A failed save in a chat whose mentions-only choice still waits for MDK while Group messages is on leaves MDK at
     * All, so the category that is on keeps alerting instead of being dropped by a rollback to direct mentions only.
     */
    @Test
    fun failedSaveKeepsAllWhileAnotherCategoryIsOn() =
        runTest {
            val (state, gateway) = chatModeState()
            try {
                val commits = state.alertCommitSwitch()
                val alerts = state.installAlertPreferences(commits)
                assertTrue(alerts.setEnabled("alice", "group", NotificationChannelSpec.GROUP_MESSAGES, true))
                state.chatMutePreferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
                gateway.duringModeWrite = { commits.failing = true }
                assertFalse(state.saveAlertChoice("alice", "group", NotificationChannelSpec.REACTIONS, true))
                assertEquals(ALL, gateway.mode("alice", "group"))
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** Which of an ordinary message, a mention and a reaction the production delivery adapter would post. */
    private fun postedKinds(state: WhiteNoiseAppState): List<Boolean> =
        listOf(update(), update().copy(isMention = true), update().copy(reactionEmoji = "👍"))
            .map { state.shouldPostNotification(it, engineMuted = false) }

    /** A plain group message for alice in "group". */
    private fun update() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:alice:message",
            conversationKey = "conversation:alice:group",
            accountRef = "alice",
            accountIdHex = "alice",
            groupIdHex = "group",
            isDm = false,
            messageIdHex = "message",
            sender = NotificationUserFfi("sender", "Sender", null),
            receiver = NotificationUserFfi("alice", "Alice", null),
            previewText = "Hello",
            timestampMs = 1234,
        )
}
