package dev.ipf.whitenoise.android.state

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unit coverage for presentation-only optimistic read projection on chat-list rows (#5602). */
class ChatListOptimisticReadOverlayTest {
    @Test
    fun exactLastMessageMatchClearsUnreadAndMentionsEvenWithoutTimelineTimestamp() {
        val overlay = ChatListOptimisticReadOverlay()
        val row =
            unreadRow(
                lastId = MSG_B,
                lastAt = 200uL,
                unreadCount = 4uL,
                unreadMentionCount = 2uL,
                manuallyMarkedUnread = true,
            )
        val intent =
            overlay.begin(
                accountRef = ALICE,
                runtimeGeneration = 1,
                groupIdHex = GROUP_ID,
                readMessageIdHex = MSG_B.uppercase(),
                readTimelineAt = null,
                clearsManualUnread = true,
            )

        val projected = overlay.projectRow(ALICE, runtimeGeneration = 1, row = row)
        assertEquals(0uL, projected.unreadCount)
        assertFalse(projected.hasUnread)
        assertEquals(null, projected.firstUnreadMessageIdHex)
        assertEquals(0uL, projected.unreadMentionCount)
        assertFalse(projected.unreadMention)
        assertFalse(projected.manuallyMarkedUnread)

        assertTrue(overlay.finish(intent))
        assertFalse(overlay.hasActiveIntents())
        assertSame(row, overlay.projectRow(ALICE, runtimeGeneration = 1, row = row))
    }

    @Test
    fun newerReadTimestampCoversOlderLastMessageWhileOlderReadPreservesUnread() {
        val overlay = ChatListOptimisticReadOverlay()
        val olderTail = unreadRow(lastId = MSG_A, lastAt = 100uL, unreadCount = 2uL)
        val newerTail = unreadRow(lastId = MSG_C, lastAt = 300uL, unreadCount = 2uL, unreadMentionCount = 1uL)

        overlay.begin(
            accountRef = ALICE,
            runtimeGeneration = 1,
            groupIdHex = GROUP_ID,
            readMessageIdHex = MSG_B,
            readTimelineAt = 200uL,
            clearsManualUnread = true,
        )

        val covered = overlay.projectRow(ALICE, runtimeGeneration = 1, row = olderTail)
        assertEquals(0uL, covered.unreadCount)
        assertFalse(covered.hasUnread)

        val uncovered = overlay.projectRow(ALICE, runtimeGeneration = 1, row = newerTail)
        assertSame(newerTail, uncovered)
        assertEquals(2uL, uncovered.unreadCount)
        assertEquals(1uL, uncovered.unreadMentionCount)
        assertTrue(uncovered.unreadMention)
    }

    @Test
    fun overlappingIntentsRetireByIdentityWithoutDroppingRemainingIntent() {
        val overlay = ChatListOptimisticReadOverlay()
        val row = unreadRow(lastId = MSG_B, lastAt = 200uL, unreadCount = 1uL)
        val older =
            overlay.begin(
                accountRef = ALICE,
                runtimeGeneration = 1,
                groupIdHex = GROUP_ID,
                readMessageIdHex = MSG_A,
                readTimelineAt = 100uL,
                clearsManualUnread = true,
            )
        val newer =
            overlay.begin(
                accountRef = ALICE,
                runtimeGeneration = 1,
                groupIdHex = GROUP_ID,
                readMessageIdHex = MSG_B,
                readTimelineAt = 200uL,
                clearsManualUnread = true,
            )

        assertEquals(0uL, overlay.projectRow(ALICE, 1, row).unreadCount)
        assertTrue(overlay.finish(older))
        assertEquals(0uL, overlay.projectRow(ALICE, 1, row).unreadCount)
        assertTrue(overlay.finish(newer))
        assertEquals(1uL, overlay.projectRow(ALICE, 1, row).unreadCount)
    }

    @Test
    fun suppressingManualUnreadClearPreservesManualAttentionEvenWhenLastMessageIsCovered() {
        val overlay = ChatListOptimisticReadOverlay()
        val row =
            unreadRow(
                lastId = MSG_B,
                lastAt = 200uL,
                unreadCount = 2uL,
                manuallyMarkedUnread = true,
            )
        val intent =
            overlay.begin(
                accountRef = ALICE,
                runtimeGeneration = 1,
                groupIdHex = GROUP_ID,
                readMessageIdHex = MSG_B,
                readTimelineAt = 200uL,
                clearsManualUnread = true,
            )

        assertTrue(overlay.suppressManualUnreadClear(ALICE, GROUP_ID))
        assertFalse(intent.clearsManualUnread)
        val projected = overlay.projectRow(ALICE, 1, row)
        assertEquals(0uL, projected.unreadCount)
        assertTrue(projected.manuallyMarkedUnread)
        assertTrue(projected.hasUnread)
    }

    @Test
    fun accountAndRuntimeGenerationIsolateProjection() {
        val overlay = ChatListOptimisticReadOverlay()
        val row = unreadRow(lastId = MSG_B, lastAt = 200uL, unreadCount = 3uL)
        overlay.begin(
            accountRef = ALICE,
            runtimeGeneration = 1,
            groupIdHex = GROUP_ID,
            readMessageIdHex = MSG_B,
            readTimelineAt = 200uL,
            clearsManualUnread = true,
        )

        assertSame(row, overlay.projectRow(BOB, runtimeGeneration = 1, row = row))
        assertSame(row, overlay.projectRow(ALICE, runtimeGeneration = 2, row = row))
        assertEquals(0uL, overlay.projectRow(ALICE, runtimeGeneration = 1, row = row).unreadCount)
    }

    private fun unreadRow(
        lastId: String,
        lastAt: ULong,
        unreadCount: ULong,
        unreadMentionCount: ULong = 0uL,
        manuallyMarkedUnread: Boolean = false,
    ) = stateBChatRow().copy(
        groupIdHex = GROUP_ID,
        lastMessage =
            stateBChatPreview().copy(
                messageIdHex = lastId,
                timelineAt = lastAt,
            ),
        unreadCount = unreadCount,
        hasUnread = unreadCount > 0uL || manuallyMarkedUnread,
        firstUnreadMessageIdHex = if (unreadCount > 0uL) lastId else null,
        unreadMentionCount = unreadMentionCount,
        unreadMention = unreadMentionCount > 0uL,
        manuallyMarkedUnread = manuallyMarkedUnread,
    )

    private companion object {
        const val ALICE = "alice"
        const val BOB = "bob"
        const val GROUP_ID = "group-overlay"
        val MSG_A = "aa".repeat(32)
        val MSG_B = "bb".repeat(32)
        val MSG_C = "cc".repeat(32)
    }
}
