package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Opening a chat whose first unread message is far back reaches it with one exact window jump instead of paging
 * older 50 rows at a time while the transcript stays hidden, and keeps the read-anchor check that moves a stale
 * boundary (#3942).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationEntryUnreadJumpTest {
    /** A first unread message off the opening window is installed by one jump and no history pages. */
    @Test
    fun farFirstUnreadLoadsWithOneJumpAndNoPages() =
        runBlocking {
            val jumped =
                page(
                    listOf(record(ANCHOR_ID, 49uL), record(TARGET_ID, 50uL), record(NEXT_ID, 51uL)),
                    hasMoreAfter = true,
                )
            val subscription = subscription(jumpOutcomes = mutableListOf(jumpWindow(jumped)))
            withController(subscription) { controller ->
                val loaded = controller.loadConversationEntryUnreadMessageAvailable(TARGET_ID, ANCHOR_ID)

                assertTrue(loaded)
                assertEquals(1, subscription.jumpCallCount)
                assertEquals(0, subscription.backwardsCallCount)
                assertEquals(0, subscription.forwardsCallCount)
                assertTrue(controller.timeline.any { it.record.messageIdHex == TARGET_ID })
            }
        }

    /** A read anchor newer than the jumped window is paged in, so the resolver can still see the id is stale. */
    @Test
    fun readAnchorNewerThanTheJumpedWindowIsPagedIn() =
        runBlocking {
            val jumped = page(listOf(record(TARGET_ID, 50uL)), hasMoreAfter = true)
            val newer =
                page(listOf(record(TARGET_ID, 50uL), record(ANCHOR_ID, 60uL), record(SEED_ID, 200uL)))
            val subscription =
                subscription(
                    jumpOutcomes = mutableListOf(jumpWindow(jumped)),
                    forwardsOutcomes = mutableListOf(TimelinePageOutcome.Advanced(newer)),
                )
            withController(subscription) { controller ->
                val loaded = controller.loadConversationEntryUnreadMessageAvailable(TARGET_ID, ANCHOR_ID)

                assertTrue(loaded)
                assertEquals(1, subscription.forwardsCallCount)
                assertEquals(0, subscription.backwardsCallCount)
                assertTrue(controller.timelineRecords.containsKey(ANCHOR_ID))
            }
        }

    /** Without an exact jump, entry keeps paging older until the first unread message is in (#2575). */
    @Test
    fun unsupportedJumpFallsBackToOlderPages() =
        runBlocking {
            val older = page(listOf(record(TARGET_ID, 50uL), record(SEED_ID, 200uL)), hasMoreBefore = true)
            val subscription =
                subscription(backwardsOutcomes = mutableListOf(TimelinePageOutcome.Advanced(older)))
            withController(subscription) { controller ->
                val loaded = controller.loadConversationEntryUnreadMessageAvailable(TARGET_ID, ANCHOR_ID)

                assertTrue(loaded)
                assertEquals(1, subscription.jumpCallCount)
                assertEquals(1, subscription.backwardsCallCount)
            }
        }

    /** A subscription opened at one newest row with older history behind it, scripted for jumps and pages. */
    private fun subscription(
        jumpOutcomes: MutableList<ConversationJumpOutcome> = mutableListOf(),
        backwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
        forwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
    ) = ScriptedConversationTimelineSubscription(
        snapshotPage = page(listOf(record(SEED_ID, 200uL)), hasMoreBefore = true),
        backwardsOutcomes = backwardsOutcomes,
        forwardsOutcomes = forwardsOutcomes,
        jumpOutcomes = jumpOutcomes,
    )

    /** An exact-message jump that installs [page]. */
    private fun jumpWindow(page: TimelinePageFfi) = ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(page))

    /** An authoritative window with explicit pagination flags. */
    private fun page(
        messages: List<TimelineMessageRecordFfi>,
        hasMoreBefore: Boolean = true,
        hasMoreAfter: Boolean = false,
    ) = TimelinePageFfi(messages = messages, hasMoreBefore = hasMoreBefore, hasMoreAfter = hasMoreAfter)

    /** A plain chat row ordered by its position in history. */
    private fun record(
        messageId: String,
        timelineAt: ULong,
    ) = timelineRecord(messageId = messageId, timelineAt = timelineAt)

    /** Owns a controller around one scripted subscription and tears it down afterwards. */
    private suspend fun withController(
        subscription: ScriptedConversationTimelineSubscription,
        block: suspend (ConversationController) -> Unit,
    ) {
        val scripted =
            ScriptedConversationLiveSubscriptions(
                timelineScripts = listOf(subscription),
                group = conversationTimelineTestGroup(),
            )
        val controller =
            ConversationController(
                appState = conversationTimelineTestAppState(scripted.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        try {
            awaitConversationCondition {
                controller.timelineSubscription === subscription && controller.hasMoreBefore
            }
            shadowOf(Looper.getMainLooper()).idle()
            block(controller)
        } finally {
            controller.onCleared()
            awaitOpenedTimelineSubscriptionsClosed(scripted)
        }
    }

    private companion object {
        val SEED_ID = "aa".repeat(32)
        val ANCHOR_ID = "bb".repeat(32)
        val TARGET_ID = "cc".repeat(32)
        val NEXT_ID = "dd".repeat(32)
    }
}
