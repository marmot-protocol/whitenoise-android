package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Production-path coverage for when a resolved sender name rewrites a posted invite card (#2412): once per
 * posted card, and never after the card has left the tray.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InviteNameRefreshPathTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager = context.getSystemService(NotificationManager::class.java)
    private val invite = groupInviteUpdate(sender = notificationUser(displayName = null))
    private val writes = AtomicInteger(0)

    /** Grants posting, clears the tray and counts the invite card's platform writes. */
    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.cancelAll()
        ConversationCardPostSynchronizer.testHook =
            object : ConversationCardTestHook {
                /** Counts a completed write for the invite's own key only. */
                override fun onBarrier(
                    op: ConversationCardOp,
                    barrier: ConversationCardBarrier,
                    notificationTag: String,
                    notificationId: Int,
                ) {
                    val write = op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE
                    if (write && notificationTag == invite.notificationKey) writes.incrementAndGet()
                }
            }
    }

    /** Releases the synchronizer hook and the tray. */
    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager.cancelAll()
    }

    /** A card already rewritten with a resolved name is not rewritten again when the name changes later. */
    @Test
    fun aRefreshedInviteIsNotRewrittenAgain() =
        withPostedInvite { fixture ->
            resolveSender(fixture, "Alice Resolved")
            awaitWrites(fixture, 2)

            resolveSender(fixture, "Alice Renamed")
            awaitProfileWork(fixture)

            assertEquals(2, writes.get())
        }

    /** A resolved name for an invite card the user already dismissed writes nothing. */
    @Test
    fun aDismissedInviteIsNotRewritten() =
        withPostedInvite { fixture ->
            manager.cancel(invite.notificationKey, LocalNotificationFormatter.MESSAGE_NOTIFICATION_ID)

            resolveSender(fixture, "Alice Resolved")
            awaitProfileWork(fixture)

            assertEquals(1, writes.get())
            assertEquals(0, manager.activeNotifications.count { it.tag == invite.notificationKey })
        }

    /** Posts the invite with an unresolved sender through the production path, then runs [block]. */
    private fun withPostedInvite(block: suspend (NotificationBootstrapTestFixture) -> Unit) =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    emitStartupNotification = false,
                    notificationUsersHaveDisplayNames = false,
                    localDisplayName = null,
                )
            try {
                fixture.bootstrap()
                // A warm name cache leaves the first post's late text correction nothing to change, so the shared
                // write permit stays with the name refresh.
                fixture.warmNpubCache()
                fixture.runWithMainLooperPumping { fixture.appState.processNotificationUpdateForTest(invite) }
                awaitWrites(fixture, 1)
                fixture.runWithMainLooperPumping { delay(NO_EXTRA_WRITE_WINDOW_MS) }
                assertEquals(1, writes.get())
                block(fixture)
            } finally {
                fixture.close()
            }
        }

    /** Resolves the invite sender's display name to [name], as a profile lookup would. */
    private fun resolveSender(
        fixture: NotificationBootstrapTestFixture,
        name: String,
    ) {
        fixture.appState.applyAccountSwitchProfileSeed(
            AccountSwitchProfileSeed(
                accountIdHex = invite.sender.accountIdHex,
                profile = null,
                displayName = name,
                avatarUrl = null,
            ),
        )
    }

    /** Pumps the main looper until the profile work a resolved name started has finished, then a short window. */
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

    /** Pumps the main looper until the invite card has been written [count] times. */
    private suspend fun awaitWrites(
        fixture: NotificationBootstrapTestFixture,
        count: Int,
    ) {
        fixture.runWithMainLooperPumping {
            withTimeout(AWAIT_TIMEOUT_MS) {
                while (writes.get() < count) delay(10L)
            }
        }
    }

    private companion object {
        const val AWAIT_TIMEOUT_MS = 30_000L
        const val NO_EXTRA_WRITE_WINDOW_MS = 500L
    }
}
