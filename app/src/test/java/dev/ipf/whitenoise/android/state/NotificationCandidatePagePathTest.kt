package dev.ipf.whitenoise.android.state

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.os.Looper
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.notifications.ConversationCardPostedRegistry
import dev.ipf.whitenoise.android.notifications.LocalNotificationFormatter
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** #2065, #3323: the read-state gate judges a candidate by the latest page, then the reconciliation page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationCandidatePagePathTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    private val context: Application = RuntimeEnvironment.getApplication()
    private val cardKey = LocalNotificationFormatter.conversationDismissalKey(ACCOUNT_REF, GROUP_ID)

    /** Grants posting and starts from an empty tray. */
    @Before
    fun setUp() {
        ConversationCardPostedRegistry.resetForTests()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager().cancelAll()
    }

    /** Clears the tray for the next suite. */
    @After
    fun tearDown() {
        manager().cancelAll()
    }

    /** A read message the latest page no longer holds is judged from the wider page, so it never posts. */
    @Test
    fun aReadMessageBeyondTheLatestPageIsWithheld() {
        val limits = CopyOnWriteArrayList<UInt?>()
        val (outcome, sawCard) =
            runCase(readRow(marker = NEWER_ID), limits) { limit ->
                if (limit != null && limit > LATEST_PAGE_LIMIT) {
                    listOf(record(NEWER_ID, 12uL), record(MESSAGE_ID, 5uL))
                } else {
                    listOf(record(NEWER_ID, 12uL))
                }
            }
        assertEquals(NotificationCandidateState.Read.logValue, outcome)
        assertTrue("the gate must fall back to the wider page", limits.any { it == WIDER_PAGE_LIMIT })
        assertFalse("a read message beyond the latest page must not post", sawCard)
    }

    /** Delivers the message against [row] and [page], recording requested [limits]; returns outcome and tray state. */
    private fun runCase(
        row: ChatListRowFfi,
        limits: MutableList<UInt?>,
        page: (UInt?) -> List<TimelineMessageRecordFfi>,
    ): Pair<String, Boolean> =
        runBlocking {
            val gateOutcome = CompletableDeferred<String>()
            NotificationBootstrapTestFixture(
                context = context,
                groupIdHex = GROUP_ID,
                messageIdHex = MESSAGE_ID,
                onChatListRow = { _, _ -> row },
                onTimelineQuery = { _, query ->
                    limits += query.limit
                    TimelinePageFfi(page(query.limit), false, false)
                },
                notificationFirstPostTimingObserver = { event ->
                    if (event.stage == NotificationFirstPostTimingStage.CandidateGateComplete) {
                        gateOutcome.complete(event.outcome)
                    }
                },
            ).use { fixture ->
                fixture.bootstrap()
                withTimeout(AWAIT_TIMEOUT_MS) { pumpUntil { gateOutcome.isCompleted } }
                gateOutcome.await() to pumpFor(NO_POST_WINDOW_MS)
            }
        }

    private fun record(
        id: String,
        timelineAt: ULong,
    ) = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected)

    /** The fixture conversation's chat-list row with its read marker at [marker]. */
    private fun readRow(marker: String): ChatListRowFfi =
        chatRow(GROUP_ID).copy(
            lastReadMessageIdHex = marker,
            lastReadTimelineAt = 12uL,
            unreadCount = 0uL,
            hasUnread = false,
        )

    private fun manager(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    /** Whether the fixture conversation's message card is in the tray. */
    private fun cardActive() = manager().activeNotifications.any { it.tag == cardKey.tag && it.id == cardKey.id }

    private suspend fun pumpUntil(done: () -> Boolean) {
        while (!done()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PUMP_STEP_MS))
            delay(PUMP_STEP_MS)
        }
    }

    /** Pumps the main looper for [millis] and reports whether the card was ever seen. */
    private suspend fun pumpFor(millis: Long): Boolean {
        var sawCard = cardActive()
        repeat((millis / PUMP_STEP_MS).toInt()) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(PUMP_STEP_MS))
            delay(PUMP_STEP_MS)
            sawCard = sawCard || cardActive()
        }
        return sawCard
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val GROUP_ID = "ab12cd34"
        val MESSAGE_ID = "ab".repeat(32)
        val NEWER_ID = "cd".repeat(32)
        const val LATEST_PAGE_LIMIT = 30u
        const val WIDER_PAGE_LIMIT = 200u
        const val NO_POST_WINDOW_MS = 1_500L
        const val PUMP_STEP_MS = 10L
        const val AWAIT_TIMEOUT_MS = 60_000L
    }
}
