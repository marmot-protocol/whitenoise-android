package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.ui.conversation.ConversationEntryUnreadSnapshot
import dev.ipf.whitenoise.android.ui.conversation.resolveConversationEntryUnreadMessageId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Invariant gate: unread entry installs a first unread message missing from the opening window with one exact window
 * jump, but never jumps away from a loaded read anchor, because that anchor is what moves a stale boundary (#3942).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationEntryUnreadJumpCoverageTest {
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

    /** A stale first unread older than the loaded read anchor still resolves to the message after the anchor. */
    @Test
    fun staleFirstUnreadBehindLoadedReadAnchorResolvesAfterTheAnchor() =
        runBlocking {
            val opening = page(listOf(record(ANCHOR_ID, 100uL), record(NEXT_ID, 101uL)))
            val older =
                page(listOf(record(TARGET_ID, 10uL), record(ANCHOR_ID, 100uL), record(NEXT_ID, 101uL)))
            val staleJump = page(listOf(record(TARGET_ID, 10uL)), hasMoreAfter = true)
            val subscription =
                subscription(
                    snapshotPage = opening,
                    jumpOutcomes = mutableListOf(jumpWindow(staleJump)),
                    backwardsOutcomes = mutableListOf(TimelinePageOutcome.Advanced(older)),
                )
            withController(subscription) { controller ->
                val resolved =
                    resolveConversationEntryUnreadMessageId(
                        snapshot =
                            ConversationEntryUnreadSnapshot(
                                count = 1,
                                firstUnreadMessageId = TARGET_ID,
                                readAnchorMessageId = ANCHOR_ID,
                            ),
                        timeline = { controller.timeline },
                        loadUntilMessageAvailable = { id ->
                            controller.loadConversationEntryUnreadMessageAvailable(id, ANCHOR_ID)
                        },
                    )

                assertEquals(NEXT_ID, resolved)
                assertEquals(0, subscription.jumpCallCount)
            }
        }

    /** A first unread MDK no longer retains is reported unavailable at once, without paging older history. */
    @Test
    fun missingFirstUnreadStopsWithoutOlderPages() =
        runBlocking {
            val older = page(listOf(record(NEXT_ID, 150uL), record(SEED_ID, 200uL)), hasMoreBefore = true)
            val subscription =
                subscription(
                    jumpOutcomes = mutableListOf(ConversationJumpOutcome.Missing),
                    backwardsOutcomes = mutableListOf(TimelinePageOutcome.Advanced(older)),
                )
            withController(subscription) { controller ->
                val loaded = controller.loadConversationEntryUnreadMessageAvailable(TARGET_ID, ANCHOR_ID)

                assertFalse(loaded)
                assertEquals(1, subscription.jumpCallCount)
                assertEquals(0, subscription.backwardsCallCount)
                assertTrue(controller.timelineRecords.containsKey(SEED_ID))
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

    /** A subscription opened at [snapshotPage] with older history behind it, scripted for jumps and pages. */
    private fun subscription(
        snapshotPage: TimelinePageFfi = page(listOf(record(SEED_ID, 200uL))),
        jumpOutcomes: MutableList<ConversationJumpOutcome> = mutableListOf(),
        backwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
    ) = ScriptedConversationTimelineSubscription(
        snapshotPage = snapshotPage,
        backwardsOutcomes = backwardsOutcomes,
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
