package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi.ALL
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
            val (state, gateway) = freshState()
            try {
                state.chatMutePreferences.setNotifyForMode("alice", "group", ChatNotifyMode.MENTIONS_ONLY)
                state.chatMutePreferences.setNotifyForMode("bob", "group", ChatNotifyMode.MENTIONS_ONLY)
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("alice", "group"))
                assertEquals(ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY, gateway.mode("bob", "group"))
                assertTrue(state.chatMutePreferences.pendingModes().isEmpty())
                assertTrue(ChatMutePreferences(RuntimeEnvironment.getApplication()).pendingModes().isEmpty())
            } finally {
                state.mutationsScope.cancel()
            }
        }

    /** A failed write keeps the choice and its local effect, and the next launch finishes the move. */
    @Test
    fun failedMdkCallsKeepTheChoiceForTheNextLaunch() =
        runTest {
            val (state, gateway) = freshState()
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
                state.mutationsScope.cancel()
            }
        }

    /** A stored All moves to MDK as All and leaves the Android store. */
    @Test
    fun storedAllMovesToMdkAsAll() =
        runTest {
            val (state, gateway) = freshState()
            try {
                state.chatMutePreferences.setNotifyForMode("alice", "other", ChatNotifyMode.ALL)
                state.migrateLegacyMutePreferences()
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "other"))
                assertTrue(state.chatMutePreferences.pendingModes().isEmpty())
            } finally {
                state.mutationsScope.cancel()
            }
        }

    /** A mentions-only chat with a category turned on keeps notifying exactly as before once MDK owns the mode. */
    @Test
    fun enabledCategoryMovesToAllAndPinsTheOtherCategoriesOff() =
        runTest {
            val (state, gateway) = freshState()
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
                state.mutationsScope.cancel()
            }
        }

    /** Turning on a category in a mentions-only chat moves MDK to All so it stops dropping those messages. */
    @Test
    fun enablingACategoryInAMentionsOnlyChatMovesMdkToAll() =
        runTest {
            val (state, gateway) = freshState()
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
                state.mutationsScope.cancel()
            }
        }

    /** A failed MDK mode write leaves the category off, so the switch never claims what MDK still drops. */
    @Test
    fun failedModeWriteLeavesTheCategoryOff() =
        runTest {
            val (state, gateway) = freshState()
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
                state.mutationsScope.cancel()
            }
        }

    /** Turning a category on reads MDK's mode itself, so an unread or unreadable mode never skips the MDK write. */
    @Test
    fun categorySaveUsesMdksModeNotTheScreensGuess() =
        runTest {
            val (state, gateway) = freshState()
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
                state.mutationsScope.cancel()
            }
        }

    /** After a confirmed write the screen can show the written mode even when its follow-up read fails. */
    @Test
    fun confirmedWriteIsRememberedForTheScreen() =
        runTest {
            val (state, gateway) = freshState()
            try {
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                assertTrue(state.saveAlertChoice("alice", "group", NotificationChannelSpec.GROUP_MESSAGES, true))
                gateway.failReads = true
                assertNull(state.conversationNotifyModeOrNull("alice", "group"))
                assertEquals(ChatNotifyMode.ALL, state.lastWrittenNotifyMode("alice", "group"))
                assertNull(state.lastWrittenNotifyMode("alice", "other"))
            } finally {
                state.mutationsScope.cancel()
            }
        }

    /** Which of an ordinary message, a mention and a reaction the production delivery adapter would post. */
    private fun postedKinds(state: WhiteNoiseAppState): List<Boolean> =
        listOf(update(), update().copy(isMention = true), update().copy(reactionEmoji = "👍"))
            .map { state.shouldPostNotification(it, engineMuted = false) }

    /** Builds an app state whose MDK mute boundary is [ModeGateway], with no runtime or network. */
    private fun TestScope.freshState(): Pair<WhiteNoiseAppState, ModeGateway> {
        val context = RuntimeEnvironment.getApplication()
        context
            .getSharedPreferences("whitenoise.chat_mute", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "alice",
            )
        val gateway = ModeGateway()
        WhiteNoiseAppState::class.java.getDeclaredField("chatMuteRepository").apply {
            isAccessible = true
            set(state, ChatMuteRepository(gateway, UnconfinedTestDispatcher(testScheduler)))
        }
        return state to gateway
    }

    /** MDK's per-chat settings for any account and group, with switchable read and write failures. */
    private class ModeGateway : ChatMuteGateway {
        val settings = mutableMapOf<Pair<String, String>, ChatNotificationSettingsFfi>()
        var failReads = false
        var failWrites = false
        var writes = 0

        /** The stored mode for one chat. */
        fun mode(
            accountRef: String,
            groupIdHex: String,
        ) = read(accountRef, groupIdHex).mode

        /** Returns the chat's settings, defaulting to an unmuted All chat. */
        override fun read(
            accountRef: String,
            groupIdHex: String,
        ): ChatNotificationSettingsFfi {
            check(!failReads) { "read failed" }
            val unmutedAll = ChatNotificationSettingsFfi(accountRef, accountRef, groupIdHex, false, null, 0, ALL)
            return settings[accountRef to groupIdHex] ?: unmutedAll
        }

        /** Mutes are not part of these tests. */
        override fun mute(
            accountRef: String,
            groupIdHex: String,
            mutedUntilMs: Long?,
        ): ChatNotificationSettingsFfi = error("mute is outside this test")

        /** Unmutes are not part of these tests. */
        override fun unmute(
            accountRef: String,
            groupIdHex: String,
        ): ChatNotificationSettingsFfi = error("unmute is outside this test")

        /** Stores [mode] unless writes are failing, before MDK applies anything. */
        override fun setMode(
            accountRef: String,
            groupIdHex: String,
            mode: ChatNotificationModeFfi,
        ): ChatNotificationSettingsFfi {
            val failing = failWrites
            val updated = read(accountRef, groupIdHex).copy(mode = mode)
            check(!failing) { "write failed" }
            settings[accountRef to groupIdHex] = updated
            writes++
            return updated
        }
    }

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
