package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi.ALL
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
                joinScopesAndResetMain(state)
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
            val (state, gateway) = freshState()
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
            val (state, gateway) = freshState()
            try {
                val commits = CommitSwitch(state.appContext.getSharedPreferences(ALERTS, Context.MODE_PRIVATE))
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
     * Two saves for one chat run in tap order: turning Group messages off while an earlier save that turns it on is
     * still inside MDK leaves it off, because the later save waits for the earlier one instead of finishing first.
     */
    @Test
    fun overlappingSavesForOneChatKeepTapOrder() =
        runTest {
            val (state, gateway) = freshState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringModeWrite = { holdInMdk(inMdk, release) }
                state.joiningOwnedWork {
                    val on = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    val off = launch { state.saveAlertChoice("alice", "group", group, false) }
                    awaitInRealTime { state.conversationAlertPreferences.choice("alice", "group", group) != null }
                    release.countDown()
                    joinAll(on, off)
                }
                assertEquals(false, state.conversationAlertPreferences.choice("alice", "group", group))
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /**
     * A save still inside MDK when its account is signed out and wiped writes nothing once it resumes: the wiped
     * account gets no alert choice or plaintext group id back on disk, and no rollback reaches MDK.
     */
    @Test
    fun saveResumingAfterTheAccountWipeWritesNothing() =
        runTest {
            val (state, gateway) = freshState(mdk = Dispatchers.IO)
            val release = CountDownLatch(1)
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                val inMdk = CompletableDeferred<Unit>()
                gateway.duringModeWrite = { holdInMdk(inMdk, release) }
                var mdkWrites = 0
                state.joiningOwnedWork {
                    val save = launch { state.saveAlertChoice("alice", "group", group, true) }
                    inMdk.await()
                    mdkWrites = gateway.writes
                    state.accountSession.teardownSuppression.suppressing("alice") {
                        assertTrue(state.conversationAlertPreferences.clearAccount("alice"))
                        release.countDown()
                        save.join()
                    }
                }
                val alerts = state.appContext.getSharedPreferences(ALERTS, Context.MODE_PRIVATE)
                assertEquals(emptyList<String>(), alerts.all.keys.filter { it.startsWith(sha256Hex("alice")) })
                assertNull(state.conversationAlertPreferences.choice("alice", "group", group))
                assertEquals(mdkWrites, gateway.writes)
            } finally {
                release.countDown()
                joinScopesAndResetMain(state)
            }
        }

    /** Switching to another account while a save is inside MDK still finishes it, because the user already chose it. */
    @Test
    fun switchingAccountsDuringASaveStillFinishesIt() =
        runTest {
            val (state, gateway) = freshState()
            try {
                val group = NotificationChannelSpec.GROUP_MESSAGES
                gateway.settings["alice" to "group"] =
                    gateway.read("alice", "group").copy(mode = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY)
                gateway.duringModeWrite = { state.switchActiveAccount("bob") }
                assertTrue(state.joiningOwnedWork { state.saveAlertChoice("alice", "group", group, true) })
                assertEquals(ChatNotificationModeFfi.ALL, gateway.mode("alice", "group"))
                assertEquals(true, state.conversationAlertPreferences.choice("alice", "group", group))
                assertNull(state.toast)
            } finally {
                joinScopesAndResetMain(state)
            }
        }

    /** Runs [block], then waits for every job it started on the account-owned mutation scope. */
    private suspend fun <T> WhiteNoiseAppState.joiningOwnedWork(block: suspend () -> T): T {
        val before =
            mutationsScope.coroutineContext.job.children
                .toSet()
        return block().also {
            (
                mutationsScope.coroutineContext.job.children
                    .toSet() - before
            ).joinAll()
        }
    }

    /** Signals [inMdk] from inside an MDK write, then holds that write on its real thread until [release] opens. */
    private fun holdInMdk(
        inMdk: CompletableDeferred<Unit>,
        release: CountDownLatch,
    ) {
        inMdk.complete(Unit)
        release.await(HOLD_SECONDS, TimeUnit.SECONDS)
    }

    /** Waits up to [OVERLAP_MILLIS] of real time for [condition], since the writes it watches run on real threads. */
    private suspend fun awaitInRealTime(condition: () -> Boolean) {
        withContext(Dispatchers.Default) { withTimeoutOrNull(OVERLAP_MILLIS) { while (!condition()) delay(5) } }
    }

    /** Makes [accountRef] the active account through the private setter an account switch uses. */
    private fun WhiteNoiseAppState.switchActiveAccount(accountRef: String) {
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(this, accountRef)
    }

    /** The lowercase SHA-256 hex the alert store prefixes an account's keys with. */
    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Points the process-wide alert-choice adapter for this state's context at [prefs], and returns it. */
    private fun WhiteNoiseAppState.installAlertPreferences(prefs: SharedPreferences): ConversationAlertPreferences {
        val alerts = ConversationAlertPreferences(appContext, prefs)
        Class
            .forName("dev.ipf.whitenoise.android.state.AppStateNotificationMutesKt")
            .getDeclaredField("alertPreferenceHolder")
            .apply { isAccessible = true }
            .set(null, appContext to alerts)
        return alerts
    }

    /** Real preferences whose commits report failure, without writing, once [failing] is set. */
    private class CommitSwitch(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        @Volatile var failing = false

        /** Hands out an editor whose commit fails, without writing, while [failing] is set. */
        override fun edit(): SharedPreferences.Editor {
            val editor = delegate.edit()
            return object : SharedPreferences.Editor by editor {
                /** Commits through the real editor unless commits are failing. */
                override fun commit(): Boolean = !failing && editor.commit()
            }
        }
    }

    /** Which of an ordinary message, a mention and a reaction the production delivery adapter would post. */
    private fun postedKinds(state: WhiteNoiseAppState): List<Boolean> =
        listOf(update(), update().copy(isMention = true), update().copy(reactionEmoji = "👍"))
            .map { state.shouldPostNotification(it, engineMuted = false) }

    /**
     * Builds an app state for signed-in alice and bob whose MDK mute boundary is [ModeGateway] on [mdk], or on the
     * test scheduler when it is null, with no runtime or network. Main runs on the test scheduler, so work on the
     * account-owned mutation scope runs under [runTest] — tear down with [joinScopesAndResetMain]. Pass a real
     * dispatcher as [mdk] to hold an MDK call.
     */
    private fun TestScope.freshState(mdk: CoroutineDispatcher? = null): Pair<WhiteNoiseAppState, ModeGateway> {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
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
                accounts = listOf("alice", "bob").map { UiOtherFixtures.account(it, it) },
                activeAccountRef = "alice",
            )
        val gateway = ModeGateway()
        WhiteNoiseAppState::class.java.getDeclaredField("chatMuteRepository").apply {
            isAccessible = true
            set(state, ChatMuteRepository(gateway, mdk ?: UnconfinedTestDispatcher(testScheduler)))
        }
        return state to gateway
    }

    /** MDK's per-chat settings for any account and group, with switchable read and write failures. */
    private class ModeGateway : ChatMuteGateway {
        val settings = mutableMapOf<Pair<String, String>, ChatNotificationSettingsFfi>()
        var failReads = false
        var failWrites = false
        var writes = 0

        /** Runs inside each mode write after MDK stored the mode and before the call returns. */
        var duringModeWrite: () -> Unit = {}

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

        /** Stores [mode] unless writes are failing, then runs [duringModeWrite] while the call is still in flight. */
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
            duringModeWrite()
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

    private companion object {
        /** The file behind the production alert-choice adapter. */
        const val ALERTS = "whitenoise.conversation_alerts"

        /** How long an overlapping save gets to finish when nothing holds it back. */
        const val OVERLAP_MILLIS = 300L

        /** The longest an MDK write is held before the test lets it go anyway. */
        const val HOLD_SECONDS = 10L
    }
}
