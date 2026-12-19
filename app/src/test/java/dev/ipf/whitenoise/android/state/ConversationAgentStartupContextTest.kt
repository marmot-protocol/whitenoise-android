package dev.ipf.whitenoise.android.state

import android.os.Looper
import dev.ipf.marmotkit.AgentItemFfi
import dev.ipf.marmotkit.AgentItemStateFfi.DONE
import dev.ipf.marmotkit.ConversationAnchorKindFfi.FIRST_UNREAD
import dev.ipf.marmotkit.ConversationAnchorKindFfi.LATEST
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.ui.conversation.conversationTimelineRowVisible
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Qualifies a cold conversation open through the real controller and its native window boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ConversationAgentStartupContextTest {
    /** A 10:1 fixture gets 19 visible rows on its first published page with one extra native read. */
    @Test
    fun denseChatFillsFirstPublishedTranscriptInOneRound() {
        val history = agentStartupRows(220)
        val baseline = agentStartupWindow(history.takeLast(50))
        val wideWindow = agentStartupWindow(history.takeLast(200))
        val readCursor = history[197].messageIdHex
        val adoptedReadState =
            wideWindow.frame.readState.copy(
                initialized = true,
                lastReadMessageIdHex = readCursor,
                lastReadTimelineAt = 198uL,
            )
        val expanded = wideWindow.copy(frame = wideWindow.frame.copy(readState = adoptedReadState))
        StartupFixture(baseline, expanded).use { fixture ->
            fixture.awaitPublished(expanded)
            assertEquals(5, baseline.page.messages.count(::conversationTimelineRowVisible))
            assertEquals(19, fixture.controller.timeline.count(::conversationTimelineRowVisible))
            assertEquals(listOf(50u, 200u), fixture.requestedRows)
            assertEquals(0, fixture.first.backwardsCallCount + fixture.requireWider().backwardsCallCount)
            assertEquals(1, fixture.first.closeCallCount)
            assertSame(fixture.requireWider(), fixture.controller.window.readySubscription)
            assertEquals(VisitStartRead(readCursor, 198uL), fixture.controller.visitStartRead.value)
            assertTrue(fixture.controller.window.followsLatest)
        }
    }

    /** Ordinary history stays at 50 raw rows, including when there are older rows available. */
    @Test
    fun ordinaryChatUsesOnlyTheExistingOpeningRequest() {
        val first = agentStartupWindow(agentStartupRows(50, hiddenPerVisible = 0))
        StartupFixture(first).use { fixture ->
            fixture.awaitPublished(first)
            assertEquals(listOf(50u), fixture.requestedRows)
            assertEquals(50, fixture.controller.timeline.count(::conversationTimelineRowVisible))
            assertSame(fixture.first, fixture.controller.window.readySubscription)
        }
    }

    /** More history may move the native index but must keep the actual unread message. */
    @Test
    fun expandedUnreadWindowKeepsItsOpeningMessage() {
        val rows = agentStartupRows(220)
        val target = rows[109].messageIdHex
        val first = agentStartupWindow(rows.subList(85, 135), firstUnreadId = target)
        val wider = agentStartupWindow(rows.subList(10, 210), firstUnreadId = target)
        StartupFixture(first, wider).use { fixture ->
            fixture.awaitPublished(wider)
            val anchor = requireNotNull(fixture.controller.window.frame).anchor
            assertEquals(FIRST_UNREAD, anchor.kind)
            assertEquals(target, wider.page.messages[requireNotNull(anchor.index).toInt()].messageIdHex)
            assertEquals(listOf(50u, 200u), fixture.requestedRows)
        }
    }

    /** A first unread message near the start can fill visible context using the newer side of the window. */
    @Test
    fun unreadNearRetainedHistoryStartUsesNewerContext() {
        val rows = agentStartupRows(220)
        val target = rows[10].messageIdHex
        val first = agentStartupWindow(rows.take(50), hasMoreBefore = false, firstUnreadId = target)
        val wider = agentStartupWindow(rows.take(200), hasMoreBefore = false, firstUnreadId = target)
        StartupFixture(first, wider).use { fixture ->
            fixture.awaitPublished(wider)
            assertEquals(4, first.page.messages.count(::conversationTimelineRowVisible))
            assertEquals(18, fixture.controller.timeline.count(::conversationTimelineRowVisible))
            assertEquals(listOf(50u, 200u), fixture.requestedRows)
            val anchor = requireNotNull(fixture.controller.window.frame).anchor
            assertEquals(FIRST_UNREAD, anchor.kind)
            assertEquals(target, wider.page.messages[requireNotNull(anchor.index).toInt()].messageIdHex)
            assertSame(fixture.requireWider(), fixture.controller.window.readySubscription)
            assertFalse(fixture.controller.window.followsLatest)
        }
    }

    /** Anchor drift discards the competing generation even if it would paint more context. */
    @Test
    fun changedUnreadAnchorLeavesTheFirstWindowInUse() {
        val rows = agentStartupRows(220)
        val first = agentStartupWindow(rows.subList(85, 135), firstUnreadId = rows[109].messageIdHex)
        val changed = agentStartupWindow(rows.subList(10, 210), firstUnreadId = rows[120].messageIdHex)
        StartupFixture(first, changed).use { fixture ->
            fixture.awaitPublished(first)
            assertEquals(listOf(50u, 200u), fixture.requestedRows)
            assertEquals(1, fixture.requireWider().closeCallCount)
            assertSame(fixture.first, fixture.controller.window.readySubscription)
            assertFalse(fixture.controller.window.followsLatest)
        }
    }

    /** The sparse first page is usable if the optional read stalls, and a late replacement is closed. */
    @Test
    fun timedOutWideReadKeepsTheOriginalAndClosesItsLateHandle() {
        val history = agentStartupRows(220)
        val original = agentStartupWindow(history.takeLast(50))
        val wider = agentStartupWindow(history.takeLast(200))
        val release = CountDownLatch(1)
        StartupFixture(original, wider).use { fixture ->
            val wideHandle = fixture.requireWider()
            wideHandle.beforeSnapshotReply = { check(release.await(5, TimeUnit.SECONDS)) }
            try {
                fixture.controller.start()
                awaitConversationCondition { wideHandle.snapshotCallCount == 1 }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
                fixture.awaitPublished(original)
                assertFalse(fixture.controller.isHoldingInitialPageForEventCards)
                assertEquals(0, wideHandle.closeCallCount)
            } finally {
                release.countDown()
            }
            awaitConversationCondition { wideHandle.closeCallCount == 1 }
            assertSame(fixture.first, fixture.controller.window.readySubscription)
            assertEquals(0, wideHandle.nextWindowCallCount)
        }
    }
}

private class StartupFixture(
    original: InstalledConversationWindow,
    expanded: InstalledConversationWindow? = null,
) : AutoCloseable {
    val requestedRows = CopyOnWriteArrayList<UInt>()
    val first = subscription(original)
    private val wider = expanded?.let(::subscription)
    private val group = conversationTimelineTestGroup()
    private val subscriptions =
        ConversationLiveSubscriptions(
            openTimeline = { _, _, limit ->
                requestedRows += limit
                when (limit) {
                    50u -> first
                    200u -> requireWider()
                    else -> error("unexpected opening limit $limit")
                }
            },
            openGroupState = { _, _ -> ScriptedConversationGroupStateSubscription(group) },
        )
    val controller =
        ConversationController(
            appState = conversationTimelineTestAppState(subscriptions),
            initialGroup = group,
            initialMemberSnapshot = conversationTimelineMemberSnapshot(),
            groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
        )

    /** Starts the controller and waits for the expected page to become authoritative and ready. */
    fun awaitPublished(window: InstalledConversationWindow) {
        controller.start()
        awaitConversationCondition {
            controller.hasPublishedAuthoritativeTimeline && controller.window.readySubscription != null
        }
        assertEquals(window.page.messages.map { it.messageIdHex }, timelineMessageIds(controller))
    }

    /** Returns the wider handle configured for tests that exercise the optional read. */
    fun requireWider(): ScriptedTimelineSubscription = requireNotNull(wider)

    /** Clears the controller and waits for every opened handle to close. */
    override fun close() {
        controller.onCleared()
        awaitConversationCondition {
            first.closeCallCount == 1 && (200u !in requestedRows || wider?.closeCallCount == 1)
        }
    }

    /** Installs native frame metadata alongside the scripted snapshot reply. */
    private fun subscription(window: InstalledConversationWindow): ScriptedTimelineSubscription =
        ScriptedTimelineSubscription(window.page).apply { installedWindow = window }
}

/** A deterministic mix of completed tool records and chat messages, with no synthetic body parsing. */
internal fun agentStartupRows(
    count: Int,
    hiddenPerVisible: Int = 10,
): List<TimelineMessageRecordFfi> =
    (1..count).map { number ->
        val id = number.toString(16).padStart(64, '0')
        val row = timelineRecord(id, number.toULong(), plaintext = "Message $number")
        if (number % (hiddenPerVisible + 1) == 0) {
            row
        } else {
            row.copy(
                kind = AgentItemReader.ITEM_KIND,
                agentItem =
                    AgentItemFfi(
                        version = 1uL,
                        state = DONE,
                        title = "Tool",
                        harness = "codex",
                        itemId = id,
                        seq = 0uL,
                        itemType = "tool",
                        fieldsJson = "{}",
                        session = null,
                        turn = null,
                        startedByMessageIdHex = null,
                        settles = emptyList(),
                        alerts = false,
                    ),
            )
        }
    }

/** Builds a bounded opening page with the same anchor and read metadata as the production window seam. */
internal fun agentStartupWindow(
    rows: List<TimelineMessageRecordFfi>,
    hasMoreBefore: Boolean = true,
    firstUnreadId: String? = null,
): InstalledConversationWindow {
    val frame = MarmotWindowTestFakes.conversationFrame("Opening context")
    val kind = if (firstUnreadId == null) LATEST else FIRST_UNREAD
    val anchorIndex =
        if (firstUnreadId == null) rows.lastIndex else rows.indexOfFirst { it.messageIdHex == firstUnreadId }
    return InstalledConversationWindow(
        TimelinePageFfi(messages = rows, hasMoreBefore = hasMoreBefore, hasMoreAfter = firstUnreadId != null),
        frame.copy(
            anchor = ConversationAnchorOutcomeFfi(kind, anchorIndex.toUInt()),
            readState = frame.readState.copy(firstUnreadMessageIdHex = firstUnreadId),
        ),
    )
}
