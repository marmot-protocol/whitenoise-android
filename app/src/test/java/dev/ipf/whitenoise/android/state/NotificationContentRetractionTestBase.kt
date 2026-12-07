package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.RuntimeProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineProjectionUpdateFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardBarrier
import dev.ipf.whitenoise.android.notifications.ConversationCardOp
import dev.ipf.whitenoise.android.notifications.ConversationCardPostSynchronizer
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.ConversationCardTestHook
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.LocalNotificationPresenter
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Shared setup and helpers for NotificationContentRetractionTest and NotificationReadStateGateTest. */
internal abstract class NotificationContentRetractionTestBase {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    protected val context: Application = RuntimeEnvironment.getApplication()
    protected val cardKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)

    /** Grants posting and starts from an empty tray. */
    @Before
    fun setUp() {
        ConversationCardPostedRegistry.resetForTests()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager().cancelAll()
    }

    /** Releases synchronizer hooks and clears the tray. */
    @After
    fun tearDown() {
        ConversationCardPostSynchronizer.testHook = null
        manager().cancelAll()
    }

    /** Pre-posts the fixture's card as an earlier process would, then starts a process that must cancel it. */
    protected suspend fun assertRestartReconciliationCancels(
        timeline: () -> TimelinePageFfi,
        row: () -> ChatListRowFfi?,
    ) {
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                emitStartupNotification = false,
                onTimelineMessages = { _, _ -> timeline() },
                onChatListRow = { _, _ -> row() },
            )
        try {
            assertTrue(LocalNotificationPresenter(context).show(fixture.update, shortNpub = { "sender" }))
            assertTrue(cardActive())

            fixture.bootstrap()
            fixture.awaitRuntimeEventSubscription()
            awaitCardGone()
        } finally {
            fixture.close()
        }
    }

    /** An accepted-deletion projection update for [messageIdHex]. */
    protected fun deletion(messageIdHex: String): MarmotEventFfi =
        MarmotEventFfi.ProjectionUpdated(
            RuntimeProjectionUpdateFfi(
                accountIdHex = ACCOUNT_REF,
                accountLabel = ACCOUNT_REF,
                update =
                    TimelineProjectionUpdateFfi(
                        groupIdHex = GROUP_ID,
                        messages = emptyList(),
                        changes =
                            listOf(
                                TimelineMessageChangeFfi.Upsert(
                                    TimelineUpdateTriggerFfi.MESSAGE_DELETED,
                                    record(messageIdHex, 12uL, deleted = true),
                                ),
                            ),
                        chatListRow = null,
                        chatListTrigger = ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED,
                    ),
            ),
        )

    /** Counts serialized first writes so a test can prove one landed. */
    protected fun countWrites(writes: AtomicInteger) =
        object : ConversationCardTestHook {
            override fun onBarrier(
                op: ConversationCardOp,
                barrier: ConversationCardBarrier,
                notificationTag: String,
                notificationId: Int,
            ) {
                if (op == ConversationCardOp.SHOW_NOTIFY && barrier == ConversationCardBarrier.AFTER_WRITE) {
                    writes.incrementAndGet()
                }
            }
        }

    /** MDK's report that [groupIdHex]'s read state changed. */
    protected fun readStateChanged(groupIdHex: String = GROUP_ID): MarmotEventFfi =
        MarmotEventFfi.ProjectionUpdated(
            RuntimeProjectionUpdateFfi(
                accountIdHex = ACCOUNT_REF,
                accountLabel = ACCOUNT_REF,
                update =
                    TimelineProjectionUpdateFfi(
                        groupIdHex = groupIdHex,
                        messages = emptyList(),
                        changes = emptyList(),
                        chatListRow = readRow(marker = MESSAGE_ID),
                        chatListTrigger = ChatListUpdateTriggerFfi.UNREAD_CHANGED,
                    ),
            ),
        )

    /** Every text the fixture card carries, including its retained MessagingStyle history. */
    protected fun activeCardText(): String? =
        manager()
            .activeNotifications
            .firstOrNull { it.tag == cardKey.tag && it.id == cardKey.id }
            ?.notification
            ?.let { notification ->
                val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
                val texts = style?.messages.orEmpty().map { it.text.toString() }
                (texts + notification.extras.toString()).joinToString("|")
            }

    /** One timeline row at [timelineAt]. */
    protected fun record(
        id: String,
        timelineAt: ULong,
        deleted: Boolean = false,
    ) = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected).copy(deleted = deleted)

    /** The fixture conversation's chat-list row with its read marker at [marker]. */
    protected fun readRow(
        marker: String,
        unread: ULong = 0uL,
        firstUnread: String? = null,
    ): ChatListRowFfi =
        chatRow(GROUP_ID).copy(
            lastReadMessageIdHex = marker,
            lastReadTimelineAt = 12uL,
            unreadCount = unread,
            hasUnread = unread > 0uL,
            firstUnreadMessageIdHex = firstUnread,
        )

    /** The platform notification manager. */
    protected fun manager(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    /** Whether the fixture conversation's message card is in the tray. */
    protected fun cardActive() = manager().activeNotifications.any { it.tag == cardKey.tag && it.id == cardKey.id }

    /** Pumps the main looper until the fixture card leaves the tray. */
    protected suspend fun awaitCardGone() {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (cardActive()) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /** Pumps the main looper while waiting for a deterministic race checkpoint. */
    protected suspend fun awaitLatch(latch: CountDownLatch) {
        withTimeout(AWAIT_TIMEOUT_MS) {
            while (latch.count > 0L) {
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1L))
                delay(1L)
            }
        }
    }

    /**
     * Runs [block] with the receipt and group-sync event streams' reopen backoff, reconciliation retry and read
     * follow-up shortened to [millis] of real time, so a test that walks through a retry does not wait out
     * production's seconds.
     */
    protected suspend fun <T> withShortReceiptLoopDelays(
        millis: Long = SHORT_RECEIPT_LOOP_DELAY_MS,
        block: suspend () -> T,
    ): T {
        val timing = NotificationReceiptLoopTiming
        val backoff = timing.streamRetryInitialBackoffMillis
        val retry = timing.reconciliationRetryMillis
        val followUp = timing.readReconcileFollowUpMillis
        val groupSyncRetry = GroupSyncEventListener.retryInitialMillis
        timing.streamRetryInitialBackoffMillis = millis
        GroupSyncEventListener.retryInitialMillis = millis
        timing.reconciliationRetryMillis = millis
        timing.readReconcileFollowUpMillis = millis
        try {
            return block()
        } finally {
            timing.streamRetryInitialBackoffMillis = backoff
            timing.reconciliationRetryMillis = retry
            timing.readReconcileFollowUpMillis = followUp
            GroupSyncEventListener.retryInitialMillis = groupSyncRetry
        }
    }

    /** Lets queued work run for [millis] so an unwanted post would have landed, and reports whether one ever did. */
    protected suspend fun pumpFor(millis: Long): Boolean {
        var sawCard = cardActive()
        repeat((millis / PUMP_STEP_MS).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PUMP_STEP_MS))
            delay(PUMP_STEP_MS)
            sawCard = sawCard || cardActive()
        }
        return sawCard
    }

    protected companion object {
        const val ACCOUNT_REF = "account-a"
        const val GROUP_ID = "ab12cd34"
        val MESSAGE_ID = "ab".repeat(32)
        val OLDER_ID = "aa".repeat(32)
        val NEWER_ID = "cd".repeat(32)
        const val NO_POST_WINDOW_MS = 500L
        const val PUMP_STEP_MS = 10L
        const val AWAIT_TIMEOUT_MS = 60_000L
        const val SHORT_RECEIPT_LOOP_DELAY_MS = 10L
    }
}
