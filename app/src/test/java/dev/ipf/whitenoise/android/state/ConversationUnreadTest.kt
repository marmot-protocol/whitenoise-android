package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.TimelineThreadRefFfi
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure unread/read-anchor logic for jump-to-newest, first-unread entry anchor, and monotonic read pointer. */
class ConversationUnreadTest {
    private val isMention: (TimelineMessage) -> Boolean = { it.record.messageIdHex.startsWith("m") }

    @Test
    fun unreadJump_initialUnreadStackIsOwnedByEntryAnchor() {
        val state = jump(ConversationUnreadJumpState(), listOf(r("r1"), r("r2")), anchor = "r1", unread = 1)
        assertEquals(null, state.pendingMessageId)
        assertEquals(true, state.unreadStackActive)
        assertEquals(true, state.initialized)
    }

    @Test
    fun unreadJump_landingSeededBacklogSurvivesReconciliationUntilItLeavesTheWindow() {
        val seeded = ConversationUnreadJumpState(pendingMessageId = "r1", unreadStackActive = true, initialized = true)
        val kept = jump(seeded, listOf(r("r1"), r("r2"), r("r3")), anchor = null, unread = 3)
        val retired = jump(seeded, listOf(r("r2"), r("r3")), anchor = null, unread = 3)
        assertEquals("r1", kept.pendingMessageId)
        assertEquals(null, retired.pendingMessageId)
    }

    @Test
    fun ownMessageFromAnotherDeviceIsNeverUnread() {
        val own = r("own").copy(fromOtherOwnDevice = true)
        val timeline = listOf(r("r1"), own, r("r2"))
        assertEquals(1, countUnreadIncoming(timeline, readAnchorMessageId = "r1"))
        assertEquals(2, firstUnreadReceivedIndex(timeline, unreadCount = 1))
        assertEquals(0, firstUnreadReceivedIndex(timeline, unreadCount = 2))
        assertEquals(0, countUnreadIncoming(listOf(r("r1"), own), readAnchorMessageId = "r1"))
    }

    @Test
    fun unreadJump_freezesFirstEligibleArrivalUntilStackResets() {
        val ready = jump(ConversationUnreadJumpState(), listOf(r("r1")), anchor = "r1", unread = 0)
        val captured = jump(ready, listOf(r("r1"), r("r2")), anchor = "r1", unread = 1)
        val laterArrival = jump(captured, listOf(r("r1"), r("r2"), r("r3")), anchor = "r1", unread = 2)
        assertEquals("r2", captured.pendingMessageId)
        assertEquals("r2", laterArrival.pendingMessageId)
    }

    @Test
    fun unreadJump_skipsOutgoingEditsAndDerivedGroupRows() {
        val timeline =
            listOf(
                r("anchor"),
                s("outgoing"),
                notifTimelineMsg("edit", direction = "received", kind = 1009uL),
                g("group-state"),
                r("destination"),
            )
        val state = jump(ConversationUnreadJumpState(initialized = true), timeline, anchor = "anchor", unread = 1)
        assertEquals("destination", state.pendingMessageId)
    }

    @Test
    fun unreadJump_consumedOrMissingTargetCannotRetargetCurrentStack() {
        val captured = ConversationUnreadJumpState("r2", unreadStackActive = true, initialized = true)
        val missing = jump(captured, listOf(r("r1"), r("r3")), anchor = "r1", unread = 1)
        val laterArrival = jump(missing, listOf(r("r1"), r("r3"), r("r4")), anchor = "r1", unread = 2)
        assertEquals(null, missing.pendingMessageId)
        assertEquals(null, laterArrival.pendingMessageId)
    }

    @Test
    fun unreadJump_tailSuppressesStackAndZeroUnreadArmsNextStack() {
        val captured = ConversationUnreadJumpState("r2", unreadStackActive = true, initialized = true)
        val atTail = jump(captured, listOf(r("r1"), r("r2")), anchor = "r1", unread = 1, nearBottom = true)
        val reset = jump(atTail, listOf(r("r1"), r("r2")), anchor = "r2", unread = 0, nearBottom = true)
        val nextStack = jump(reset, listOf(r("r1"), r("r2"), r("r3")), anchor = "r2", unread = 1)
        assertEquals(null, atTail.pendingMessageId)
        assertEquals(false, reset.unreadStackActive)
        assertEquals("r3", nextStack.pendingMessageId)
    }

    @Test
    fun recoveredOlderPagePreservesThePendingUnreadTarget() {
        val captured = ConversationUnreadJumpState("r2", unreadStackActive = true, initialized = true)
        val timeline = listOf(r("older-1"), r("older-2"), r("r1"), r("r2"))
        assertEquals(captured, jump(captured, timeline, anchor = "r1", unread = 1))
    }

    @Test
    fun firstUnread_returnsMinusOne_whenNothingUnread() {
        assertEquals(-1, firstUnreadReceivedIndex(listOf(r("r1"), s("s1")), unreadCount = 0))
    }

    @Test
    fun firstUnread_returnsMinusOne_whenTimelineEmpty() {
        assertEquals(-1, firstUnreadReceivedIndex(emptyList(), unreadCount = 3))
    }

    @Test
    fun firstUnread_singleUnread_returnsLastReceivedIndex() {
        assertEquals(1, firstUnreadReceivedIndex(listOf(r("r1"), r("r2")), unreadCount = 1))
    }

    @Test
    fun firstUnread_countsBackwardOverInterleavedSends() {
        val timeline = listOf(r("r1"), s("s1"), r("r2"), s("s2"), r("r3"))
        assertEquals(2, firstUnreadReceivedIndex(timeline, unreadCount = 2))
        assertEquals(0, firstUnreadReceivedIndex(timeline, unreadCount = 3))
    }

    @Test
    fun firstUnread_returnsMinusOne_whenUnreadExceedsLoadedReceived() {
        assertEquals(-1, firstUnreadReceivedIndex(listOf(s("s1"), r("r1"), r("r2")), unreadCount = 5))
    }

    @Test
    fun firstUnread_returnsMinusOne_whenAllSent() {
        assertEquals(-1, firstUnreadReceivedIndex(listOf(s("s1"), s("s2")), unreadCount = 1))
    }

    @Test
    fun firstUnread_skipsTrailingSentRow() {
        assertEquals(0, firstUnreadReceivedIndex(listOf(r("r1"), s("s1")), unreadCount = 1))
    }

    @Test
    fun firstUnread_notificationBacklogAnchorsOldestInsteadOfNewestNotifiedMessage() {
        val timeline = unreadReceivedRange(1, 6)
        val anchorIndex = firstUnreadReceivedIndex(timeline, unreadCount = 5)
        assertEquals("r1", timeline[anchorIndex].record.messageIdHex)
        assertEquals("r5", timeline.last().record.messageIdHex)
    }

    @Test
    fun restoredOlderViewportCannotRegressDurableReadAnchor() {
        val timeline = unreadReceivedRange(1, 59)
        val anchor = advanceConversationReadAnchor(timeline, null, durableAnchorId = "r38", candidateIndex = 19)
        assertEquals("r38", anchor)
        assertEquals(20, countUnreadIncoming(timeline, anchor))
    }

    @Test
    fun restoredWindowBeforeDurableAnchorKeepsOffWindowWatermark() {
        val timeline = unreadReceivedRange(1, 31)
        assertEquals("r80", advanceConversationReadAnchor(timeline, null, durableAnchorId = "r80", candidateIndex = 19))
    }

    @Test
    fun fullyLoadedTailRebasesDurableAnchorThatExpiredOutOfTheTimeline() {
        val timeline = unreadReceivedRange(1, 4)
        val anchor =
            advanceConversationReadAnchor(
                timeline = timeline,
                currentUiAnchorId = null,
                durableAnchorId = "expired-read-watermark",
                candidateIndex = timeline.lastIndex,
                canRebaseMissingAnchor = true,
            )
        assertEquals("r3", anchor)
        assertEquals(0, countUnreadIncoming(timeline, anchor))
    }

    @Test
    fun optimisticAnchorRebasesToConfirmedCandidateInTheSameSlot() {
        val durableId = "11".repeat(32)
        val confirmedId = "22".repeat(32)
        val optimisticId = "123e4567-e89b-12d3-a456-426614174000"
        val timeline = listOf(r(durableId), s(confirmedId))
        val anchor = advanceConversationReadAnchor(timeline, optimisticId, durableId, candidateIndex = 1)
        assertEquals(confirmedId, anchor)
        assertEquals(0, countUnreadIncoming(timeline, anchor))
    }

    @Test
    fun reconciledEntryUnreadClearsInflatedProjectionWhenLoadedAnchorIsAtBottom() {
        val timeline = unreadReceivedRange(1, 4)
        assertEquals(0, reconciledConversationEntryUnreadCount(3, timeline, readAnchorMessageId = "r3"))
    }

    @Test
    fun reconciledEntryUnreadUsesMessagesAfterLoadedReadAnchor() {
        val timeline = unreadReceivedRange(1, 4)
        assertEquals(2, reconciledConversationEntryUnreadCount(3, timeline, readAnchorMessageId = "r1"))
    }

    @Test
    fun reconciledEntryUnreadPreservesBacklogLargerThanLoadedWindowWithoutAnchor() {
        assertEquals(
            50,
            reconciledConversationEntryUnreadCount(50, listOf(r("r1"), r("r2")), readAnchorMessageId = null),
        )
    }

    @Test
    fun unreadCount_nullAnchor_countsAllReceived() {
        assertEquals(2, countUnreadIncoming(listOf(r("r1"), s("s1"), r("r2")), readAnchorMessageId = null))
    }

    @Test
    fun unreadCount_skipsGroupSystemRows() {
        val timeline = listOf(r("r1"), g("g1"), r("r2"), g("g2"))
        assertEquals(1, countUnreadIncoming(timeline, readAnchorMessageId = "r1"))
        assertEquals(2, countUnreadIncoming(timeline, readAnchorMessageId = null))
    }

    @Test
    fun unreadCount_emptyTimeline_isZero() {
        assertEquals(0, countUnreadIncoming(emptyList(), readAnchorMessageId = "anything"))
    }

    @Test
    fun unreadCount_anchorAtLastRow_isZero() {
        assertEquals(0, countUnreadIncoming(listOf(r("r1"), r("r2")), readAnchorMessageId = "r2"))
    }

    @Test
    fun unreadCount_anchorMidList_countsOnlyReceivedAfter() {
        assertEquals(2, countUnreadIncoming(listOf(r("r1"), s("s1"), r("r2"), r("r3")), readAnchorMessageId = "s1"))
    }

    @Test
    fun unreadCount_ownSendsAfterAnchorAreNotCounted() {
        assertEquals(0, countUnreadIncoming(listOf(r("r1"), s("s1"), s("s2")), readAnchorMessageId = "r1"))
    }

    @Test
    fun unreadCount_missingAnchor_fallsBackToCountingAll() {
        assertEquals(2, countUnreadIncoming(listOf(r("r1"), r("r2")), readAnchorMessageId = "evicted"))
    }

    @Test
    fun unreadCount_missingAnchor_treatsAsNothingRead_withInterleavedSends() {
        assertEquals(2, countUnreadIncoming(listOf(r("r1"), s("s1"), r("r2")), readAnchorMessageId = "evicted"))
    }

    @Test
    fun unreadCount_duplicateAnchorId_bindsToFirstOccurrence() {
        assertEquals(2, countUnreadIncoming(listOf(r("r1"), r("r1"), r("r2")), readAnchorMessageId = "r1"))
    }

    @Test
    fun unreadCount_isStableWhenOlderMessagesArePrepended() {
        val before = unreadReceivedRange(1, 4)
        val afterPrepend = listOf(r("old1"), r("old2")) + before
        assertEquals(1, countUnreadIncoming(before, readAnchorMessageId = "r2"))
        assertEquals(1, countUnreadIncoming(afterPrepend, readAnchorMessageId = "r2"))
    }

    @Test
    fun nextAnchor_nullCurrent_adoptsCandidate() {
        assertEquals("r2", nextReadAnchor(listOf(r("r1"), r("r2")), currentAnchorId = null, candidateIndex = 1))
    }

    @Test
    fun nextAnchor_advancesWhenCandidateDeeper() {
        assertEquals("r3", nextReadAnchor(unreadReceivedRange(1, 4), currentAnchorId = "r1", candidateIndex = 2))
    }

    @Test
    fun nextAnchor_scrollUp_keepsCurrentAnchor_noRegression() {
        assertEquals("r3", nextReadAnchor(unreadReceivedRange(1, 4), currentAnchorId = "r3", candidateIndex = 0))
    }

    @Test
    fun nextAnchor_sameRow_keepsCurrentAnchor() {
        assertEquals("r2", nextReadAnchor(listOf(r("r1"), r("r2")), currentAnchorId = "r2", candidateIndex = 1))
    }

    @Test
    fun nextAnchor_missingCandidateRow_keepsCurrentAnchor() {
        assertEquals("r1", nextReadAnchor(listOf(r("r1")), currentAnchorId = "r1", candidateIndex = 9))
    }

    @Test
    fun nextAnchor_blankCandidateId_keepsCurrentAnchor() {
        val timeline = listOf(r("r1"), notifTimelineMsg("", direction = "received"))
        assertEquals("r1", nextReadAnchor(timeline, currentAnchorId = "r1", candidateIndex = 1))
    }

    @Test
    fun nextAnchor_currentAnchorEvicted_resetsToCandidate() {
        assertEquals("r3", nextReadAnchor(listOf(r("r2"), r("r3")), currentAnchorId = "r1", candidateIndex = 1))
    }

    @Test
    fun nextAnchor_scrollUpAfterPrepend_stillNoRegression() {
        val timeline = listOf(r("old1"), r("old2"), r("r1"), r("r2"), r("r3"))
        assertEquals("r3", nextReadAnchor(timeline, currentAnchorId = "r3", candidateIndex = 1))
    }

    @Test
    fun readingForwardThenScrollingUp_decrementsThenHolds() {
        val timeline = unreadReceivedRange(1, 4)
        var anchor: String? = nextReadAnchor(timeline, currentAnchorId = null, candidateIndex = 2)
        assertEquals("r3", anchor)
        assertEquals(0, countUnreadIncoming(timeline, anchor))
        val grown = timeline + r("r4")
        assertEquals(1, countUnreadIncoming(grown, anchor))
        anchor = nextReadAnchor(grown, anchor, candidateIndex = 0)
        assertEquals("r3", anchor)
        assertEquals(1, countUnreadIncoming(grown, anchor))
        anchor = nextReadAnchor(grown, anchor, candidateIndex = 3)
        assertEquals("r4", anchor)
        assertEquals(0, countUnreadIncoming(grown, anchor))
    }

    @Test
    fun mentions_fromTheAccountsOtherDeviceAreNotUnread() {
        val own = r("m2").copy(fromOtherOwnDevice = true)
        assertEquals(listOf("m1"), unreadReceivedMentionIds(listOf(r("m1"), own), null, isMention))
    }

    @Test
    fun mentions_nullAnchor_countsAllReceivedMentions() {
        assertEquals(listOf("m1", "m3"), unreadReceivedMentionIds(listOf(r("m1"), r("r2"), r("m3")), null, isMention))
    }

    @Test
    fun mentions_missingAnchorHidesChip() {
        assertEquals(
            emptyList<String>(),
            unreadReceivedMentionIds(listOf(r("m1"), r("m2")), "not-in-window", isMention),
        )
    }

    @Test
    fun mentions_anchorSet_countsOnlyAfterAnchor() {
        assertEquals(listOf("m3"), unreadReceivedMentionIds(listOf(r("m1"), r("r2"), r("m3")), "r2", isMention))
    }

    @Test
    fun mentions_excludeSentNonMentionAndNonChatKinds() {
        val timeline = listOf(r("m1"), s("m2"), r("r3"), g("m4"))
        assertEquals(listOf("m1"), unreadReceivedMentionIds(timeline, null, isMention))
    }

    @Test
    fun mentions_includeThreadMessagesButNotParentlessComments() {
        val thread = threadRow("m1", TimelineThreadRefFfi(rootMessageIdHex = "root", parentMessageIdHex = "parent"))
        val comment = threadRow("m2", thread = null)
        assertEquals(listOf("m1"), unreadReceivedMentionIds(listOf(thread, comment), null, isMention))
    }

    private fun jump(
        current: ConversationUnreadJumpState,
        timeline: List<TimelineMessage>,
        anchor: String?,
        unread: Int,
        nearBottom: Boolean = false,
    ) = reconcileConversationUnreadJump(current, timeline, anchor, unread, nearBottom)

    private fun threadRow(
        id: String,
        thread: TimelineThreadRefFfi?,
    ): TimelineMessage {
        val row = projectedTimelineMessage(notifTimelineMsg(id, direction = "received", kind = 1111uL).record)
        return row.copy(projected = row.projected?.copy(thread = thread))
    }

    private fun r(id: String) = unreadReceived(id)

    private fun s(id: String) = unreadSent(id)

    private fun g(id: String) = unreadSystem(id)
}
