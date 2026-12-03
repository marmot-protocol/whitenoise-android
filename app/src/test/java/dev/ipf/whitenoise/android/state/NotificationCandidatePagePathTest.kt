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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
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

/**
 * Production-path coverage for which timeline window the read-state gate judges a message candidate by (#2065,
 * #3323): the latest page first, then the wider reconciliation page, through the real listener and presenter.
 */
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
        val sawCard =
            runCase(readRow(marker = NEWER_ID), limits) { limit ->
                if (limit != null && limit > LATEST_PAGE_LIMIT) {
                    listOf(record(NEWER_ID, 12uL), record(MESSAGE_ID, 5uL))
                } else {
                    listOf(record(NEWER_ID, 12uL))
                }
            }

        assertTrue("the gate must fall back to the wider page", limits.any { it == WIDER_PAGE_LIMIT })
        assertFalse("a read message beyond the latest page must not post", sawCard)
    }

    /** A message neither page holds cannot be ordered against the read marker, so it still posts. */
    @Test
    fun aMessageNeitherPageHoldsStillPosts() {
        val limits = CopyOnWriteArrayList<UInt?>()
        val sawCard = runCase(readRow(marker = NEWER_ID), limits) { listOf(record(NEWER_ID, 12uL)) }

        assertTrue("the gate must read the wider page", limits.any { it == WIDER_PAGE_LIMIT })
        assertTrue("an unorderable message must still alert", sawCard)
    }

    /** A message MDK already reports deleted in the latest page never posts, without a wider read. */
    @Test
    fun aDeletedRecordInTheLatestPageIsWithheld() {
        val limits = CopyOnWriteArrayList<UInt?>()
        val sawCard =
            runCase(readRow(marker = OLDER_ID, unread = 1uL), limits) {
                listOf(record(OLDER_ID, 12uL), record(MESSAGE_ID, 13uL, deleted = true))
            }

        assertFalse("a message found in the latest page needs no wider read", limits.any { it == WIDER_PAGE_LIMIT })
        assertFalse("a deleted message must not post", sawCard)
    }

    /**
     * Delivers the fixture message against [row] and the page [page] answers for each requested limit, recording
     * every requested limit in [limits], and reports whether its card was ever in the tray.
     */
    private fun runCase(
        row: ChatListRowFfi,
        limits: MutableList<UInt?>,
        page: (UInt?) -> List<TimelineMessageRecordFfi>,
    ): Boolean =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    groupIdHex = GROUP_ID,
                    messageIdHex = MESSAGE_ID,
                    onChatListRow = { _, _ -> row },
                    onTimelineQuery = { _, query ->
                        limits += query.limit
                        TimelinePageFfi(page(query.limit), false, false)
                    },
                )
            try {
                fixture.bootstrap()
                fixture.awaitUpdateConsumed()
                pumpFor(NO_POST_WINDOW_MS)
            } finally {
                fixture.close()
            }
        }

    /** One timeline row at [timelineAt]. */
    private fun record(
        id: String,
        timelineAt: ULong,
        deleted: Boolean = false,
    ) = requireNotNull(projectedTimelineMessage(timelineAppMessage(id, timelineAt)).projected).copy(deleted = deleted)

    /** The fixture conversation's chat-list row with its read marker at [marker]. */
    private fun readRow(
        marker: String,
        unread: ULong = 0uL,
    ): ChatListRowFfi =
        chatRow(GROUP_ID).copy(
            lastReadMessageIdHex = marker,
            lastReadTimelineAt = 12uL,
            unreadCount = unread,
            hasUnread = unread > 0uL,
        )

    /** The platform notification manager. */
    private fun manager(): NotificationManager = context.getSystemService(NotificationManager::class.java)

    /** Whether the fixture conversation's message card is in the tray. */
    private fun cardActive() = manager().activeNotifications.any { it.tag == cardKey.tag && it.id == cardKey.id }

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
        val OLDER_ID = "aa".repeat(32)
        val NEWER_ID = "cd".repeat(32)
        const val LATEST_PAGE_LIMIT = 30u
        const val WIDER_PAGE_LIMIT = 200u
        const val NO_POST_WINDOW_MS = 1_500L
        const val PUMP_STEP_MS = 10L
    }
}
