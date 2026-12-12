package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure decisions behind deleted-content retraction (#3323) and the read-before-post gate (#2065). */
class NotificationContentInvalidationTest {
    @Test
    fun deletedUpsertsAreRemovedMessages() {
        val change =
            TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_DELETED, projectedRecord("b", 2uL))
        assertEquals(listOf(removed("b")), removedNotificationMessages(projection(change)))
    }

    @Test
    fun reprojectedLongDeletedRowIsNotARemoval() {
        val event =
            projection(
                TimelineMessageChangeFfi.Upsert(
                    TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED,
                    projectedRecord("a", 1uL, deleted = true),
                ),
            )
        assertTrue(removedNotificationMessages(event).isEmpty())
    }

    @Test
    fun removeReasonsOtherThanQueryWindowAreRemovedMessages() {
        val event =
            projection(
                TimelineMessageChangeFfi.Remove("invalidated", TimelineRemoveReasonFfi.INVALIDATED),
                TimelineMessageChangeFfi.Remove("cleared", TimelineRemoveReasonFfi.CLEARED),
                TimelineMessageChangeFfi.Remove("pruned", TimelineRemoveReasonFfi.PRUNED),
                TimelineMessageChangeFfi.Remove("scrolled", TimelineRemoveReasonFfi.NO_LONGER_MATCHES_QUERY),
            )
        val ids = removedNotificationMessages(event).map { it.messageIdHex }
        assertEquals(listOf("invalidated", "cleared", "pruned"), ids)
    }

    @Test
    fun liveRowsAndOtherEventsAreNotRemoved() {
        val live =
            projection(
                TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, projectedRecord("a", 1uL)),
                TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.REACTION_ADDED, projectedRecord("b", 2uL)),
            )
        assertTrue(removedNotificationMessages(live).isEmpty())
        assertTrue(removedNotificationMessages(MarmotEventFfi.GroupJoined(ACCOUNT, ACCOUNT, GROUP)).isEmpty())
    }

    @Test
    fun invalidationsMatchTheExactScopedIdentity() {
        val invalidations = NotificationContentInvalidations(capacity = 4)
        invalidations.markRemoved(removed("CAFE", group = "AB12"))
        assertTrue(invalidations.isRemoved(ACCOUNT, "ab12", "cafe"))
        assertFalse(invalidations.isRemoved("account-b", "ab12", "cafe"))
        assertFalse(invalidations.isRemoved(ACCOUNT, "ab13", "cafe"))
        assertFalse(invalidations.isRemoved(ACCOUNT, "ab12", "beef"))
        assertFalse(invalidations.isRemoved(ACCOUNT, "ab12", null))
        assertFalse(invalidations.isRemoved(ACCOUNT, "ab12", ""))
    }

    @Test
    fun reactionQuoteRemovalsMatchTheExactConversation() {
        val invalidations = NotificationContentInvalidations(capacity = 4)
        assertFalse(invalidations.hasRemovalInConversation(ACCOUNT, "ab12"))
        invalidations.markRemoved(removed("CAFE", group = "AB12"))
        assertTrue(invalidations.hasRemovalInConversation(ACCOUNT, "ab12"))
        assertFalse(invalidations.hasRemovalInConversation("account-b", "ab12"))
        assertFalse(invalidations.hasRemovalInConversation(ACCOUNT, "ab123"))
        assertFalse(invalidations.hasRemovalInConversation(ACCOUNT, "ab1"))
    }

    @Test
    fun removalVersionSurvivesIdentityEvictionWithoutAffectingAnotherAccount() {
        val invalidations = NotificationContentInvalidations(capacity = 2)
        val beforeRemoval = invalidations.removalVersion(ACCOUNT)
        val otherAccountVersion = invalidations.removalVersion("account-b")
        invalidations.markRemoved(removed("cafe", group = "ab12"))
        val afterRemoval = invalidations.removalVersion(ACCOUNT)
        repeat(2) { index -> invalidations.markRemoved(removed("other-$index", group = "cd34")) }
        assertFalse(invalidations.hasRemovalInConversation(ACCOUNT, "ab12"))
        assertFalse(invalidations.isRemoved(ACCOUNT, "ab12", "cafe"))
        assertTrue(afterRemoval > beforeRemoval)
        assertTrue(invalidations.removalVersion(ACCOUNT) > afterRemoval)
        assertEquals(otherAccountVersion, invalidations.removalVersion("account-b"))
    }

    @Test
    fun invalidationsAreBoundedPerAccount() {
        val invalidations = NotificationContentInvalidations(capacity = 1)
        invalidations.markRemoved(removed("kept"))
        invalidations.markRemoved(removed("b1", account = "account-b"))
        invalidations.markRemoved(removed("b2", account = "account-b"))
        assertTrue(invalidations.isRemoved(ACCOUNT, GROUP, "kept"))
        assertFalse(invalidations.isRemoved("account-b", GROUP, "b1"))
        assertTrue(invalidations.isRemoved("account-b", GROUP, "b2"))
    }

    @Test
    fun invalidationsEvictTheOldestBeyondCapacity() {
        val invalidations = NotificationContentInvalidations(capacity = 2)
        listOf("a", "b", "a", "c").forEach { invalidations.markRemoved(removed(it)) }
        assertTrue(invalidations.isRemoved(ACCOUNT, GROUP, "a"))
        assertFalse(invalidations.isRemoved(ACCOUNT, GROUP, "b"))
        assertTrue(invalidations.isRemoved(ACCOUNT, GROUP, "c"))
    }

    @Test
    fun candidateCoveredByTheReadMarkerIsRead() {
        val row = readRow(markerId = "m", markerAt = 10uL)
        val page = listOf(projectedRecord("older", 9uL), projectedRecord("m", 10uL))
        assertEquals(NotificationCandidateState.Read, notificationCandidateState("m", row, page))
        assertEquals(NotificationCandidateState.Read, notificationCandidateState("older", row, page))
    }

    @Test
    fun newerOrAmbiguousCandidatesStayUnread() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 1uL, firstUnread = "newer")
        val page = listOf(projectedRecord("m", 10uL), projectedRecord("newer", 11uL), projectedRecord("late", 9uL))
        assertEquals(NotificationCandidateState.Unread, notificationCandidateState("newer", row, page))
        assertEquals(
            NotificationCandidateState.Unread,
            notificationCandidateState("late", row.copy(firstUnreadMessageIdHex = "late"), page),
        )
        assertEquals(
            NotificationCandidateState.Unread,
            notificationCandidateState("late", row.copy(firstUnreadMessageIdHex = "elsewhere"), page),
        )
    }

    @Test
    fun coveredCandidateBeforeTheFirstUnreadRowIsRead() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 1uL, firstUnread = "newer")
        val page = listOf(projectedRecord("older", 9uL), projectedRecord("m", 10uL), projectedRecord("newer", 11uL))
        assertEquals(NotificationCandidateState.Read, notificationCandidateState("older", row, page))
    }

    @Test
    fun missingReadStateKeepsCandidatesUnread() {
        assertEquals(NotificationCandidateState.Unread, notificationCandidateState("a", null, null))
        assertEquals(NotificationCandidateState.Unread, notificationCandidateState("a", chatRow(GROUP), null))
        val row = readRow(markerId = "m", markerAt = 10uL)
        assertEquals(NotificationCandidateState.Unread, notificationCandidateState("new", row, emptyList()))
        assertEquals(
            NotificationCandidateState.Unread,
            notificationCandidateState("new", row.copy(unreadCount = 2uL, hasUnread = true), emptyList()),
        )
    }

    @Test
    fun deletedCandidateIsRemoved() {
        val page = listOf(projectedRecord("a", 12uL, deleted = true))
        assertEquals(NotificationCandidateState.Removed, notificationCandidateState("a", null, page))
    }

    @Test
    fun reconciliationRetractsCardsCarryingRemovedContent() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 2uL, firstUnread = "x")
        val deletedUnread =
            listOf(projectedRecord("m", 10uL), projectedRecord("x", 11uL, deleted = true), projectedRecord("y", 12uL))
        val hiddenUnread = listOf(projectedRecord("m", 10uL), projectedRecord("x", 11uL), projectedRecord("y", 12uL))
        assertEquals(ActiveCardReconciliation.Retract, reconcile("y", row, deletedUnread))
        assertEquals(ActiveCardReconciliation.Retract, reconcile("y", row, hiddenUnread, hidden = setOf("X")))
        assertEquals(
            ActiveCardReconciliation.Retract,
            reconcile("y", row, listOf(projectedRecord("y", 12uL, deleted = true))),
        )
    }

    @Test
    fun reconciliationKeepsCardsWhoseRemovedContentWasAlreadyRead() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 1uL, firstUnread = "y")
        val page =
            listOf(projectedRecord("old", 9uL, deleted = true), projectedRecord("m", 10uL), projectedRecord("y", 12uL))
        assertEquals(ActiveCardReconciliation.Keep, reconcile("y", row, page))
    }

    @Test
    fun reconciliationKeepsACardStartedAfterAnEarlierDeletion() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 2uL, firstUnread = "x")
        val page =
            listOf(projectedRecord("m", 10uL), projectedRecord("x", 100uL, deleted = true), projectedRecord("y", 400uL))
        val cardStartedMs = 400_000L
        assertEquals(ActiveCardReconciliation.Keep, reconcile("y", row, page, since = cardStartedMs))
        val late =
            listOf(
                projectedRecord("m", 10uL),
                projectedRecord("x", 400uL - CARD_RECEIPT_SLACK_SECONDS.toULong(), deleted = true),
            )
        assertEquals(ActiveCardReconciliation.Retract, reconcile("y", row, late, since = cardStartedMs))
    }

    @Test
    fun reconciliationCancelsACardWhoseMessageIsRead() {
        val row = readRow(markerId = "y", markerAt = 12uL)
        val page = listOf(projectedRecord("m", 10uL), projectedRecord("y", 12uL))
        assertEquals(ActiveCardReconciliation.CancelRead, reconcile("y", row, page))
        assertEquals(ActiveCardReconciliation.Keep, reconcile(null, row, page))
    }

    @Test
    fun entryShowabilityRequiresAPresentUnreadUnhiddenRecord() {
        val row = readRow(markerId = "m", markerAt = 10uL, unread = 1uL, firstUnread = "u")
        val page =
            listOf(
                projectedRecord("m", 10uL),
                projectedRecord("u", 11uL),
                projectedRecord("d", 12uL, deleted = true),
                projectedRecord("h", 13uL),
            )
        assertTrue(isNotificationEntryShowable("u", row, page, emptySet()))
        assertFalse(isNotificationEntryShowable("m", row, page, emptySet()))
        assertFalse(isNotificationEntryShowable("d", row, page, emptySet()))
        assertFalse(isNotificationEntryShowable("h", row, page, setOf("h")))
        assertFalse(isNotificationEntryShowable("missing", row, page, emptySet()))
        assertFalse(isNotificationEntryShowable(null, row, page, emptySet()))
    }

    @Test
    fun removalWhileShownIsBoundedByTheCardsOldestEntry() {
        val page = listOf(projectedRecord("old", 10uL, deleted = true).copy(receivedAt = 100uL))
        assertFalse(hasRemovalWhileShown(page, emptySet(), cardContentSinceMs = 400_000L))
        assertTrue(hasRemovalWhileShown(page, emptySet(), cardContentSinceMs = 120_000L))
        val hiddenPage = listOf(projectedRecord("h", 10uL).copy(receivedAt = 500uL))
        assertTrue(hasRemovalWhileShown(hiddenPage, setOf("h"), 400_000L))
    }

    @Test
    fun readStateChangesNameTheirConversation() {
        val unreadEvent = chatListEvent(ChatListUpdateTriggerFfi.UNREAD_CHANGED)
        assertEquals(ACCOUNT to GROUP, readStateChangedConversation(unreadEvent))
        assertEquals(
            ACCOUNT to GROUP,
            readStateChangedConversation(chatListEvent(ChatListUpdateTriggerFfi.MANUAL_UNREAD_CHANGED)),
        )
        assertNull(readStateChangedConversation(chatListEvent(ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE)))
        assertNull(readStateChangedConversation(MarmotEventFfi.GroupJoined(ACCOUNT, ACCOUNT, GROUP)))
    }

    private fun removed(
        id: String,
        group: String = GROUP,
        account: String = ACCOUNT,
    ) = RemovedNotificationMessage(account, group, id)

    private fun chatListEvent(trigger: ChatListUpdateTriggerFfi): MarmotEventFfi =
        timelineProjectionEvent(
            accountLabel = ACCOUNT,
            groupIdHex = GROUP,
            accountIdHex = "account-hex",
            chatListRow = chatRow(GROUP),
            chatListTrigger = trigger,
        )

    private fun reconcile(
        stamped: String?,
        row: ChatListRowFfi?,
        page: List<TimelineMessageRecordFfi>,
        hidden: Set<String> = emptySet(),
        since: Long? = null,
    ): ActiveCardReconciliation = reconcileActiveConversationCard(stamped, since, row, page, hidden)

    private fun projection(vararg changes: TimelineMessageChangeFfi): MarmotEventFfi =
        timelineProjectionEvent(
            accountLabel = ACCOUNT,
            groupIdHex = GROUP,
            accountIdHex = "account-hex",
            changes = changes.toList(),
        )

    private fun readRow(
        markerId: String,
        markerAt: ULong,
        unread: ULong = 0uL,
        firstUnread: String? = null,
    ): ChatListRowFfi =
        chatRow(GROUP).copy(
            lastReadMessageIdHex = markerId,
            lastReadTimelineAt = markerAt,
            unreadCount = unread,
            hasUnread = unread > 0uL,
            firstUnreadMessageIdHex = firstUnread,
        )

    private companion object {
        const val ACCOUNT = "account-a"
        const val GROUP = "ab12"
    }
}
