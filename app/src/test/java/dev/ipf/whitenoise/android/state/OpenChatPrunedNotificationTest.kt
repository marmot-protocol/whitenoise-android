package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RetentionSweepGroupOutcomeFfi
import dev.ipf.marmotkit.RetentionSweepReportFfi
import dev.ipf.marmotkit.RetentionSweepStatusFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.media.DeletedMessageCleanups
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.alertBudgetUpdate
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** The open chat runs its own sweep, which must spare its notification's newer message like the closed-chat path. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class OpenChatPrunedNotificationTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)

    /** Clears what the test posted. */
    @After
    fun clearTray() {
        manager.cancelAll()
        ConversationCardPostedRegistry.resetForTests()
    }

    /** The open chat's sweep takes its own pruned message off the card and keeps the newer one. */
    @Test
    fun theOpenChatsSweepKeepsANewerMessage() =
        runBlocking {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val nowMillis = AtomicLong(NOW_MILLIS)
            val sweeps = AtomicInteger()
            // An own row, because an unread received one puts its expiry off and would not start the sweep.
            val expiring =
                timelineRecord(messageId = ConversationTimelineTestIds.MESSAGE_A, timelineAt = 1uL).copy(
                    direction = "sent",
                    retentionExpiresAt = (NOW_MILLIS / 1_000L).toULong() + 1uL,
                )
            // Its deadline is still ahead on the chat's own clock, but long past on the device's.
            val newer =
                timelineRecord(messageId = ConversationTimelineTestIds.MESSAGE_B, timelineAt = 2uL).copy(
                    retentionSeconds = 3_600uL,
                    retentionExpiresAt = (NOW_MILLIS / 1_000L).toULong() + 3_600uL,
                )
            val scripted =
                ScriptedConversationLiveSubscriptions(
                    timelineScripts =
                        listOf(
                            ScriptedConversationTimelineSubscription(
                                TimelinePageFfi(listOf(expiring, newer), hasMoreBefore = false, hasMoreAfter = false),
                            ),
                        ),
                    group = conversationTimelineTestGroup(),
                )
            val marmot =
                sweepingMarmot(nowMillis, sweeps)
                    .answeringTimelineReads { _, query -> steppedPage(query, listOf(newer)) }
            val controller =
                ConversationController(
                    appState =
                        conversationTimelineTestAppState(
                            scripted.subscriptions,
                            marmotRuntime = AppMarmotRuntime("test", marmot),
                            marmotIoDispatcher = io,
                        ),
                    initialGroup = conversationTimelineTestGroup(),
                    initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                    groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                    clockMillis = nowMillis::get,
                    startOnConstruction = true,
                )
            try {
                // The sweep that opening the chat runs is over, so it cannot meet the cards being written.
                awaitConversationCondition { controller.timeline.size == 2 && sweeps.get() == 1 }
                show(ConversationTimelineTestIds.MESSAGE_A)
                show(ConversationTimelineTestIds.MESSAGE_B)
                assertTrue(cardMessages().size == 2)
                nowMillis.set(NOW_MILLIS + 5_000L)
                controller.signalForegroundSweepScheduleChanged()
                awaitConversationCondition {
                    cardMessages() == listOf("hi ${ConversationTimelineTestIds.MESSAGE_B}")
                }
            } finally {
                controller.onCleared()
                awaitOpenedTimelineSubscriptionsClosed(scripted)
                io.close()
            }
        }

    /** A closed chat's sweep lets attachments be shared back again before it checks the chat's notification card. */
    @Test
    fun theClosedChatsCardCheckDoesNotHoldUpShares() =
        runBlocking {
            shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
            val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val refusedDuringCheck = CopyOnWriteArrayList<Boolean>()
            val marmot =
                sweepingMarmot(AtomicLong(NOW_MILLIS + 5_000L), AtomicInteger()).answeringTimelineReads { _, query ->
                    refusedDuringCheck += DeletedMessageCleanups.isPending
                    steppedPage(query, emptyList())
                }
            val scripted = ScriptedConversationLiveSubscriptions(emptyList(), conversationTimelineTestGroup())
            val appState =
                conversationTimelineTestAppState(
                    scripted.subscriptions,
                    marmotRuntime = AppMarmotRuntime("test", marmot),
                    marmotIoDispatcher = io,
                )
            DeletedMessageCleanups.clearForTesting()
            try {
                show(ConversationTimelineTestIds.MESSAGE_A)
                appState.runRetentionSweep(ConversationTimelineTestIds.ACCOUNT_REF, NOW_MILLIS + 5_000L)
                assertTrue("the card was checked", refusedDuringCheck.isNotEmpty())
                assertFalse("shares were refused during the check", true in refusedDuringCheck)
                assertTrue(cardMessages().isEmpty())
            } finally {
                io.close()
            }
        }

    /** Posts a message notification of the open chat, as if it had arrived before the chat was opened. */
    private suspend fun show(messageIdHex: String) {
        val update =
            alertBudgetUpdate(
                messageIdHex = messageIdHex,
                timestampMs = NOW_MILLIS,
                accountRef = ConversationTimelineTestIds.ACCOUNT_REF,
                groupIdHex = ConversationTimelineTestIds.GROUP_ID,
            )
        assertTrue(LocalNotificationPresenter(context).show(update, shortNpub = { "sender" }))
    }

    /** The texts of the chat's message card, oldest first. */
    private fun cardMessages(): List<String> {
        val key =
            LocalNotificationFormatter.conversationDismissalKey(
                ConversationTimelineTestIds.ACCOUNT_REF,
                ConversationTimelineTestIds.GROUP_ID,
            )
        return manager.activeNotifications
            .firstOrNull { it.tag == key.tag && it.id == key.id }
            ?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }
            ?.messages
            .orEmpty()
            .map { it.text.toString() }
    }

    /** An engine that counts its [sweeps] and prunes a message once [nowMillis] has passed the row's deadline. */
    private fun sweepingMarmot(
        nowMillis: AtomicLong,
        sweeps: AtomicInteger,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when {
                method.name.startsWith("sweepExpiredRetention") -> {
                    sweeps.incrementAndGet()
                    val due = nowMillis.get() > NOW_MILLIS
                    val outcome =
                        RetentionSweepGroupOutcomeFfi(
                            groupIdHex = ConversationTimelineTestIds.GROUP_ID,
                            status =
                                if (due) {
                                    RetentionSweepStatusFfi.PRUNED
                                } else {
                                    RetentionSweepStatusFfi.NO_EXPIRED_MESSAGES
                                },
                            prunedMessages = if (due) 1uL else 0uL,
                            secretsDeleted = 0uL,
                            mediaCiphertextSha256 = emptyList(),
                            failureKind = null,
                        )
                    RetentionSweepReportFfi(groups = listOf(outcome))
                }
                method.name == "toString" -> "OpenChatSweepingMarmotFake"
                method.name == "hashCode" -> System.identityHashCode(proxy)
                method.name == "equals" -> proxy === arguments?.firstOrNull()
                else -> error("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val NOW_MILLIS = 1_700_000_000_000L
    }
}
