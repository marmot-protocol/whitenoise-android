package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.groupInviteUpdate
import dev.ipf.whitenoise.android.notifications.notificationUser
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InviteNameRefreshPathTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager = context.notifManager()
    private val invite = groupInviteUpdate(sender = notificationUser(displayName = null))
    private val writes = AtomicInteger(0)

    @Before
    fun setUp() {
        context.grantPostNotificationsPermission()
        manager.cancelAll()
        ConversationCardPostSynchronizer.testHook = writeCountingCardHook(writes, tagFilter = invite.notificationKey)
    }

    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
    }

    @Test
    fun aRefreshedInviteIsNotRewrittenAgain() =
        withPostedInvite { fixture ->
            resolveSender(fixture, "Alice Resolved")
            awaitWrites(fixture, 2)
            resolveSender(fixture, "Alice Renamed")
            awaitProfileWork(fixture)
            assertEquals(2, writes.get())
        }

    @Test
    fun aDismissedInviteIsNotRewritten() =
        withPostedInvite { fixture ->
            manager.cancel(invite.notificationKey, LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID)
            resolveSender(fixture, "Alice Resolved")
            awaitProfileWork(fixture)
            assertEquals(1, writes.get())
            assertEquals(0, manager.activeNotifications.count { it.tag == invite.notificationKey })
        }

    private fun withPostedInvite(block: suspend (NotificationBootstrapTestFixture) -> Unit) =
        runBlocking {
            NotificationBootstrapTestFixture(
                context = context,
                emitStartupNotification = false,
                notificationUsersHaveDisplayNames = false,
                localDisplayName = null,
            ).use { fixture ->
                fixture.bootstrap()
                fixture.warmNpubCache()
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(invite) }
                awaitWrites(fixture, 1)
                fixture.runWithMainLooperPumping { delay(NO_EXTRA_WRITE_WINDOW_MS) }
                assertEquals(1, writes.get())
                block(fixture)
            }
        }

    private fun resolveSender(
        fixture: NotificationBootstrapTestFixture,
        name: String,
    ) {
        fixture.appState.applyAccountSwitchProfileSeed(
            AccountSwitchProfileSeed(invite.sender.accountIdHex, null, name, null),
        )
    }

    private suspend fun awaitProfileWork(fixture: NotificationBootstrapTestFixture) {
        fixture.runWithMainLooperPumping {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (fixture.appState.profileScope.coroutineContext.job.children
                        .any { it.isActive }
                ) {
                    delay(10L)
                }
            }
            delay(NO_EXTRA_WRITE_WINDOW_MS)
        }
    }

    private suspend fun awaitWrites(
        fixture: NotificationBootstrapTestFixture,
        count: Int,
    ) = fixture.runWithMainLooperPumping {
        withTimeout(AWAIT_TIMEOUT_MS) { while (writes.get() < count) delay(10L) }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 30_000L
        const val NO_EXTRA_WRITE_WINDOW_MS = 500L
    }
}
