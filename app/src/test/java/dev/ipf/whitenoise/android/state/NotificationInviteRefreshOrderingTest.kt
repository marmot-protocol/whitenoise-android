package dev.ipf.whitenoise.android.state

import android.app.Application
import android.app.Notification
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.groupInviteUpdate
import dev.ipf.whitenoise.android.notifications.notificationUser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private const val INVITE_AWAIT_TIMEOUT_MS = 30_000L
private const val NO_EXTRA_WRITE_WINDOW_MS = 250L

/** #2412: the invite identity refresh updates the live card keeping its alerting and rank. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationInviteRefreshOrderingTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager = context.notifManager()
    private val invite = groupInviteUpdate(sender = notificationUser(displayName = null))
    private val inviteKey = invite.notificationKey

    @Before
    fun setUp() {
        context.grantPostNotificationsPermission()
        manager.cancelAll()
    }

    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
    }

    @Test
    fun resolvedInviteSenderRefreshesTheLiveCardWithoutEndingItsHeadsUp() =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                emitStartupNotification = false,
                notificationUsersHaveDisplayNames = false,
                localDisplayName = null,
            ).use { fixture ->
                withCardWriteCount(tagFilter = inviteKey) { writes ->
                    fixture.bootstrap()
                    fixture.warmNpubCache()
                    fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(invite) }
                    val first = awaitInviteCard(fixture)
                    fixture.runWithMainLooperPumping { delay(NO_EXTRA_WRITE_WINDOW_MS) }
                    assertEquals(0, first.flags and Notification.FLAG_ONLY_ALERT_ONCE)
                    assertEquals(Notification.GROUP_ALERT_CHILDREN, first.groupAlertBehavior)
                    assertEquals(1, writes.get())
                    fixture.appState.applyAccountSwitchProfileSeed(
                        AccountSwitchProfileSeed(invite.sender.accountIdHex, null, RESOLVED_NAME, null),
                    )
                    val refreshed = awaitInviteCard(fixture) { writes.get() >= 2 }
                    delay(NO_EXTRA_WRITE_WINDOW_MS)
                    val refreshedBody =
                        refreshed.extras
                            .getCharSequence(Notification.EXTRA_TEXT)
                            ?.toString()
                            .orEmpty()
                    assertFalse(refreshedBody.contains(RESOLVED_NAME))
                    assertTrue(refreshed.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
                    assertEquals(first.groupAlertBehavior, refreshed.groupAlertBehavior)
                    assertEquals(first.group, refreshed.group)
                    assertEquals(first.sortKey, refreshed.sortKey)
                    assertEquals(first.channelId, refreshed.channelId)
                    assertNull(refreshed.sound)
                    assertEquals(0, refreshed.defaults)
                    assertEquals(2, writes.get())
                    assertEquals(1, manager.activeNotifications.count { it.tag == inviteKey })
                }
            }
        }

    private suspend fun awaitInviteCard(
        fixture: NotificationBootstrapTestFixture,
        ready: () -> Boolean = { true },
    ): Notification =
        fixture.runWithMainLooperPumping {
            withTimeout(INVITE_AWAIT_TIMEOUT_MS) {
                var card: Notification? = null
                while (card == null) {
                    val id = LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID
                    if (ready()) card = manager.activeCardFor(inviteKey, id)
                    if (card == null) delay(10L)
                }
                checkNotNull(card)
            }
        }

    private companion object {
        const val RESOLVED_NAME = "Alice Resolved"
    }
}
