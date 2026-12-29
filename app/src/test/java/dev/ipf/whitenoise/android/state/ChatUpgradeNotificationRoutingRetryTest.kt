package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.media.sandbox.installLocalStoreTestKeys
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.ConversationNotificationRoutingPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationScope
import dev.ipf.whitenoise.android.notifications.EXTRA_CONTENT_REDACTED
import dev.ipf.whitenoise.android.notifications.InMemorySharedPreferences
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationProfile
import dev.ipf.whitenoise.android.notifications.NotificationProfileChat
import dev.ipf.whitenoise.android.notifications.NotificationProfilePreferences
import dev.ipf.whitenoise.android.notifications.OverridableConversationNotificationCategory
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.overrideSharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Checks the Android channel selected by a first receipt while a verified move is still pending. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatUpgradeNotificationRoutingRetryTest {
    @Test
    fun firstPushWaitsForBlockedPredecessorPastItsRecordedIntermediate() =
        runBlocking {
            val context = applicationWithChannels()
            val resources = ChatUpgradeResources(context)
            resources.remember(ACCOUNT, listOf(OLD)) { true }
            assertEquals(INTERMEDIATE, resources.begin(ACCOUNT, OLD, INTERMEDIATE) { true })
            val parent = ConversationNotificationChannels.primaryMessageParent(isDm = false).id
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            seedBlockedChild(manager, parent, OLD)
            val successor = ConversationNotificationChannels.conversationChannelId(parent, shortcut(HEAD))
            val available = AtomicBoolean(false)
            val failures = AtomicInteger()
            withReceipt(
                context,
                beforePredecessorRead = {
                    if (!available.get()) {
                        failures.incrementAndGet()
                        error("predecessor read unavailable")
                    }
                },
            ) { fixture ->
                val readsBeforeReceipt = failures.get()
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(fixture.update) }
                assertTrue("the receipt attempted the keyed predecessor read", failures.get() > readsBeforeReceipt)
                assertNull("no default channel may lock in", manager.getNotificationChannel(successor))
                assertNull(fixture.activeCardNotificationOrNull())
                available.set(true)
                awaitMainLooper { !fixture.appState.notificationCandidateGate.retries.hasPending }
                assertEquals(NotificationManager.IMPORTANCE_NONE, manager.getNotificationChannel(successor)?.importance)
            }
        }

    @Test
    fun firstMentionUsesTheSavedSharedRouteWhileTheProfileMoveFails() =
        runBlocking {
            val profiles = InMemorySharedPreferences(mutateMemoryOnCommitFailure = false)
            val context =
                applicationWithChannels().overrideSharedPreferences(
                    NotificationProfilePreferences.SECURE_PREFERENCES_NAME,
                ) {
                    profiles
                }
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val parent = NotificationChannelSpec.MENTIONS.id
            val previousChild = seedBlockedChild(manager, parent, OLD)
            val routing = ConversationNotificationRoutingPreferences(context)
            val mentions = OverridableConversationNotificationCategory.MENTIONS
            val shared = ConversationNotificationScope.USE_GLOBAL_DEFAULT
            assertTrue(routing.set(shortcut(OLD), mentions, shared))
            ChatUpgradeResources(context).remember(ACCOUNT, listOf(OLD)) { true }

            withReceipt(context) { fixture ->
                enableProfileForPredecessor(fixture.appState.notificationProfiles)
                profiles.failCommits = true
                val update = fixture.update.copy(isMention = true)
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(update) }
                awaitMainLooper(timeoutMillis = 4_000L) {
                    !fixture.appState.notificationCandidateGate.retries.hasPending
                }
                assertTrue("the profile move reached the failing save", profiles.failedCommitCalls > 0)
                assertEquals(shared, routing.get(shortcut(HEAD), mentions))
                assertEquals(
                    NotificationManager.IMPORTANCE_NONE,
                    manager.getNotificationChannel(previousChild)?.importance,
                )
                val key = LocalNotificationFormatter.notificationDismissalKey(update)
                val card =
                    manager.activeNotifications.singleOrNull { it.tag == key.tag && it.id == key.id }?.notification
                assertEquals("the unread mention must use the shared channel", parent, card?.channelId)
                assertTrue(checkNotNull(card).extras.getBoolean(EXTRA_CONTENT_REDACTED))
                assertEquals(Notification.GROUP_ALERT_SUMMARY, card.groupAlertBehavior)
            }
        }

    private fun applicationWithChannels(): Context {
        installLocalStoreTestKeys()
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        NotificationChannels.ensureChannels(application)
        return application
    }

    private fun seedBlockedChild(
        manager: NotificationManager,
        parent: String,
        group: String,
    ): String {
        val shortcut = shortcut(group)
        val child = ConversationNotificationChannels.conversationChannelId(parent, shortcut)
        manager.createNotificationChannel(
            NotificationChannel(child, "Blocked chat", NotificationManager.IMPORTANCE_NONE).apply {
                setConversationId(parent, shortcut)
            },
        )
        return child
    }

    private fun enableProfileForPredecessor(profiles: NotificationProfilePreferences) {
        val allowed = setOf(NotificationProfileChat(ACCOUNT, OLD))
        val profile = NotificationProfile("saved", "Saved", allowed, false, null, 0L)
        assertTrue(profiles.save(profile))
        assertTrue(profiles.turnOn(profile.id, untilMs = null))
    }

    private suspend fun withReceipt(
        context: Context,
        beforePredecessorRead: () -> Unit = {},
        check: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        val row = StateRecords.chatListRow(groupIdHex = HEAD, title = "Upgraded chat")
        val presented = MarmotWindowTestFakes.windowSnapshot(ChatListViewFfi.CHATS, listOf(row)).rows.single()
        NotificationBootstrapTestFixture(
            context = context,
            accounts = listOf(StateRecords.accountSummary(ACCOUNT, "aa")),
            groupIdHex = HEAD,
            chatListRows = listOf(row),
            emitStartupNotification = false,
            onPresentedChatListRow = { label, id ->
                presented.takeIf { label == ACCOUNT && id == OLD }?.also { beforePredecessorRead() }
            },
        ).use { fixture ->
            fixture.bootstrap()
            check(fixture)
        }
    }

    private fun shortcut(group: String) = checkNotNull(conversationShortcutId(ACCOUNT, group))

    private companion object {
        const val ACCOUNT = "account-a"
        const val OLD = "aa11"
        const val INTERMEDIATE = "bb22"
        const val HEAD = "cc33"
    }
}
