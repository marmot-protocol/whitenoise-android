package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationPreviewPreferences
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.OTHER_ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Verifies each pending move's owner and delivery settings across foreground and background retries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeRetryOwnershipTest {
    private val old = "aa11"
    private val head = "bb22"

    /** A running retry loses permission to write subsequent stores when the selection changes. */
    @Test
    fun switchingAccountsDuringTheModeCommitStopsLaterPreferenceWrites() =
        runTest {
            val committing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val modes = blockedModeRetry(committing, release)
            val alerts = InMemorySharedPreferences()
            val stores = mapOf("whitenoise.chat_mute" to modes, "whitenoise.conversation_alerts" to alerts)
            val app = appWithChatUpgradeNotificationStores(stores)
            val channel = NotificationChannelSpec.REACTIONS
            app.chatMutePreferences.setMode(ACCOUNT, old, ChatNotifyMode.MENTIONS_ONLY)
            assertTrue(app.conversationAlertPreferences.setEnabled(ACCOUNT, old, channel, false))
            val scope = checkNotNull(app.mutationsScope.coroutineContext[Job])
            val existing = scope.children.toSet()
            try {
                app.prepareChatPreferences(ACCOUNT, head) { _, id -> head.takeIf { id == old } }
                val retry = (scope.children.toSet() - existing).single()
                awaitChatUpgradeMigration("the retry entered the notification-mode commit") { committing.count == 0L }
                app.switchMediaSessionForTest(OTHER_ACCOUNT)
                app.switchMediaSessionForTest(ACCOUNT)
                release.countDown()
                awaitChatUpgradeMigration("the stale retry exited") { retry.isCompleted }
                assertEquals(false, app.conversationAlertPreferences.choice(ACCOUNT, old, channel))
                assertNull(app.conversationAlertPreferences.choice(ACCOUNT, head, channel))
            } finally {
                release.countDown()
            }
        }

    /** A background account may finish its first move while two other accounts swap foreground ownership. */
    @Test
    fun backgroundFirstMoveSurvivesSwitchBetweenOtherAccounts() =
        runTest {
            val third = StateRecords.accountSummary("third-account", "cc")
            val app = appWithChatUpgradeNotificationStores(emptyMap(), listOf(third))
            app.chatMutePreferences.setMode(OTHER_ACCOUNT, old, ChatNotifyMode.MENTIONS_ONLY)
            val reading = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val prepare =
                async(start = CoroutineStart.UNDISPATCHED) {
                    app.prepareChatPreferences(OTHER_ACCOUNT, head) { _, id ->
                        if (id != old) return@prepareChatPreferences null
                        reading.complete(Unit)
                        release.await()
                        head
                    }
                }
            try {
                withContext(Dispatchers.IO) { withTimeout(5_000) { reading.await() } }
                app.switchMediaSessionForTest(third.label)
            } finally {
                release.complete(Unit)
            }
            prepare.await()
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(OTHER_ACCOUNT, head))
        }

    /** A background push's move belongs to its owner independently of other account selections. */
    @Test
    fun backgroundRetrySurvivesSwitchBetweenOtherAccounts() =
        runTest {
            val store = InMemorySharedPreferences()
            val third = StateRecords.accountSummary("third-account", "cc")
            val app = appWithChatUpgradeNotificationStores(mapOf("whitenoise.chat_mute" to store), listOf(third))
            app.chatMutePreferences.setMode(OTHER_ACCOUNT, old, ChatNotifyMode.MENTIONS_ONLY)
            val resources = app.conversationAlertPreferences.resources
            val scope = checkNotNull(app.mutationsScope.coroutineContext[Job])
            val existing = scope.children.toSet()
            store.failCommits = true
            val retry =
                try {
                    app.prepareChatPreferences(OTHER_ACCOUNT, head) { _, id -> head.takeIf { id == old } }
                    assertTrue(store.failedCommitCalls > 0)
                    assertTrue(old in resources.pending(OTHER_ACCOUNT))
                    val admitted = (scope.children.toSet() - existing).single()
                    app.switchMediaSessionForTest(OTHER_ACCOUNT)
                    val foreground = ChatsController(app, OTHER_ACCOUNT) { _, _ -> emptyList() }
                    try {
                        foreground.readChatUpgrade(old) { _, _ ->
                            InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
                        }
                    } finally {
                        foreground.onCleared()
                    }
                    app.switchMediaSessionForTest(third.label)
                    assertFalse("the foreground read must keep the account-owned retry", admitted.isCancelled)
                    admitted
                } finally {
                    store.failCommits = false
                }
            awaitChatUpgradeMigration("the background account's retry exited") { retry.isCompleted }
            assertEquals(ChatNotifyMode.MENTIONS_ONLY, app.chatMutePreferences.mode(OTHER_ACCOUNT, head))
            assertTrue(old !in resources.pending(OTHER_ACCOUNT))
        }

    /** A foreground verified lookup must not block Main on Android's channel mutation monitor. */
    @Test
    fun channelCleanupCheckDoesNotBlockTheMainLooper() =
        runTest {
            val app = appState()
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            val pulse = CountDownLatch(1)
            val held = CountDownLatch(1)
            val ranWhileHeld = AtomicBoolean()
            val holder =
                thread(start = true, name = "test-channel-mutation-holder") {
                    synchronized(UserEventNotificationGroup.mutationLock) {
                        held.countDown()
                        ranWhileHeld.set(pulse.await(2, TimeUnit.SECONDS))
                    }
                }
            try {
                assertTrue("the platform lock is held", held.await(5, TimeUnit.SECONDS))
                val read =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        chats.readChatUpgrade(old) { _, _ ->
                            Handler(Looper.getMainLooper()).post { pulse.countDown() }
                            InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
                        }
                    }
                awaitChatUpgradeMigration("the looper ran the next callback") { pulse.count == 0L }
                assertEquals(head, read.await()?.groupIdHex)
                assertTrue("Main stayed responsive before the platform lock was released", ranWhileHeld.get())
            } finally {
                pulse.countDown()
                holder.join(5_000L)
                chats.onCleared()
            }
        }

    @Test
    fun changingSelectionDuringChannelPreviewReadPreventsNewPlatformWrites() =
        runTest {
            val reading = CountDownLatch(1)
            val release = CountDownLatch(1)
            val armed = AtomicBoolean(false)
            val preferences =
                object : SharedPreferences by InMemorySharedPreferences() {
                    override fun getBoolean(
                        key: String?,
                        defValue: Boolean,
                    ): Boolean {
                        if (key == NotificationPreviewPreferences.KEY && armed.compareAndSet(true, false)) {
                            reading.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        return defValue
                    }
                }
            val app = appWithChatUpgradeNotificationStores(mapOf("whitenoise" to preferences))
            val context = app.appContext
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val from = checkNotNull(conversationShortcutId(ACCOUNT, old))
            val to = checkNotNull(conversationShortcutId(ACCOUNT, head))
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            val before = ConversationNotificationChannels.conversationChannelId(parent, from)
            val after = ConversationNotificationChannels.conversationChannelId(parent, to)
            NotificationChannels.ensureChannels(context)
            manager.createNotificationChannel(
                NotificationChannel(before, "Original chat", NotificationManager.IMPORTANCE_LOW).apply {
                    setConversationId(parent, from)
                },
            )
            val routing = ConversationNotificationRoutingPreferences(context)
            val category = OverridableConversationNotificationCategory.REACTIONS
            val custom = ConversationNotificationScope.CUSTOM_FOR_THIS_CHAT
            assertTrue(routing.set(from, category, custom))
            val chats = ChatsController(app, ACCOUNT) { _, _ -> emptyList() }
            try {
                armed.set(true)
                val read =
                    async {
                        chats.readChatUpgrade(old) { _, _ ->
                            InviteAcceptanceTestData.group(false, null).copy(groupIdHex = head)
                        }
                    }
                assertTrue(withContext(Dispatchers.IO) { reading.await(5, TimeUnit.SECONDS) })
                app.switchMediaSessionForTest(OTHER_ACCOUNT)
                app.switchMediaSessionForTest(ACCOUNT)
                release.countDown()
                read.await()
                assertNull(manager.getNotificationChannel(after))
                val stored = ConversationNotificationRoutingPreferences(context).state.value
                assertTrue(stored.keys.none { it.shortcutId == to })
                assertTrue(stored.keys.any { it.shortcutId == from })
            } finally {
                release.countDown()
                chats.onCleared()
            }
        }

    /** A successor's explicit return to default must survive a retry of the old custom setting. */
    @Test
    fun vibrationRetryPreservesTheNewerSystemDefault() =
        runTest {
            val store = InMemorySharedPreferences()
            val app = appWithChatUpgradeNotificationStores(mapOf("whitenoise.conversation_vibration" to store))
            val vibration = app.conversationVibrationPreferences
            vibration.setPattern(ACCOUNT, old, ConversationVibrationPattern.LONG)
            store.failCommits = true
            val resources = app.conversationAlertPreferences.resources
            try {
                app.prepareChatPreferences(ACCOUNT, head) { _, id -> head.takeIf { id == old } }
                assertTrue(store.failedCommitCalls > 0)
                assertTrue(old in resources.pending(ACCOUNT))
                vibration.setPattern(ACCOUNT, head, ConversationVibrationPattern.SHORT)
                vibration.setPattern(ACCOUNT, head, ConversationVibrationPattern.SYSTEM_DEFAULT)
            } finally {
                store.failCommits = false
            }
            awaitChatUpgradeMigration("the old vibration setting was retired") { old !in resources.pending(ACCOUNT) }
            assertEquals(ConversationVibrationPattern.SYSTEM_DEFAULT, vibration.pattern(ACCOUNT, head))
        }

    /** Fail the first mode commit and let the next one pause after it is admitted. */
    private fun blockedModeRetry(
        committing: CountDownLatch,
        release: CountDownLatch,
    ): SharedPreferences {
        val store = InMemorySharedPreferences(failNextCommit = true)
        val attempts = AtomicInteger()
        return object : SharedPreferences by store {
            override fun edit(): SharedPreferences.Editor {
                val editor = store.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun putStringSet(
                        key: String?,
                        values: MutableSet<String>?,
                    ): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }

                    override fun commit(): Boolean {
                        if (attempts.incrementAndGet() == 2) {
                            committing.countDown()
                            check(release.await(10, TimeUnit.SECONDS))
                        }
                        return editor.commit()
                    }
                }
            }
        }
    }
}
