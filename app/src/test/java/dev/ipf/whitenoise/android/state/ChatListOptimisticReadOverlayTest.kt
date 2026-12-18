package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowActionsFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure unit coverage for presentation-only optimistic read projection on chat-list rows (#5602). */
class ChatListOptimisticReadOverlayTest {
    @Test
    fun exactLastMessageMatchClearsUnreadAndMentions() {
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
    fun differentLastMessageIdNeverClearsEvenWhenTimestampIsEarlier() {
        val overlay = ChatListOptimisticReadOverlay()
        val earlierTimestampDifferentId =
            unreadRow(lastId = MSG_A, lastAt = 150uL, unreadCount = 2uL, unreadMentionCount = 1uL)
        val newerTimestampDifferentId =
            unreadRow(lastId = MSG_C, lastAt = 300uL, unreadCount = 2uL, unreadMentionCount = 1uL)

        overlay.begin(
            accountRef = ALICE,
            runtimeGeneration = 1,
            groupIdHex = GROUP_ID,
            readMessageIdHex = MSG_B,
            clearsManualUnread = true,
        )

        // Reading MSG_B (e.g. epoch 7 at t=200) must not hide MSG_A (e.g. epoch 8 at t=150).
        val crossEpoch = overlay.projectRow(ALICE, runtimeGeneration = 1, row = earlierTimestampDifferentId)
        assertSame(earlierTimestampDifferentId, crossEpoch)
        assertEquals(2uL, crossEpoch.unreadCount)
        assertEquals(1uL, crossEpoch.unreadMentionCount)

        val newer = overlay.projectRow(ALICE, runtimeGeneration = 1, row = newerTimestampDifferentId)
        assertSame(newerTimestampDifferentId, newer)
        assertEquals(2uL, newer.unreadCount)
        assertEquals(1uL, newer.unreadMentionCount)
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
                clearsManualUnread = true,
            )
        val newer =
            overlay.begin(
                accountRef = ALICE,
                runtimeGeneration = 1,
                groupIdHex = GROUP_ID,
                readMessageIdHex = MSG_B,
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
            clearsManualUnread = true,
        )

        assertSame(row, overlay.projectRow(BOB, runtimeGeneration = 1, row = row))
        assertSame(row, overlay.projectRow(ALICE, runtimeGeneration = 2, row = row))
        assertEquals(0uL, overlay.projectRow(ALICE, runtimeGeneration = 1, row = row).unreadCount)
    }

    @Test
    fun projectOptimisticReadActionsFlipsEligibleReadCapabilitiesOnly() {
        val unread = unreadRow(lastId = MSG_B, lastAt = 200uL, unreadCount = 2uL)
        val read = unread.copy(unreadCount = 0uL, hasUnread = false, firstUnreadMessageIdHex = null)
        val eligible = baseActions(canMarkRead = true, canMarkUnread = false)
        val ineligible = baseActions(canMarkRead = false, canMarkUnread = false)

        val flipped = requireNotNull(projectOptimisticReadActions(unread, read, eligible))
        assertFalse(flipped.canMarkRead)
        assertTrue(flipped.canMarkUnread)

        assertSame(eligible, projectOptimisticReadActions(unread, read, eligible, removed = true))
        assertSame(ineligible, projectOptimisticReadActions(unread, read, ineligible))
        assertSame(eligible, projectOptimisticReadActions(read, read, eligible))
    }

    private fun baseActions(
        canMarkRead: Boolean,
        canMarkUnread: Boolean,
    ) = ChatListRowActionsFfi(
        canMarkRead = canMarkRead,
        canMarkUnread = canMarkUnread,
        canPin = true,
        canUnpin = false,
        canMute = true,
        canUnmute = false,
        canArchive = true,
        canRestore = false,
        canStartLeave = true,
        canDeleteLocal = false,
    )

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
