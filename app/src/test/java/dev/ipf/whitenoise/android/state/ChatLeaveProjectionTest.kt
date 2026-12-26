package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SelfMembershipFfi.LEFT
import dev.ipf.marmotkit.SelfMembershipFfi.MEMBER
import dev.ipf.marmotkit.SelfMembershipFfi.REMOVED
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.withholdsPictures
import dev.ipf.whitenoise.android.ui.chats.chatRowMembershipStatus
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.chatRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the chat list combines a leave from MDK's two records of a chat, the row and the group, which arrive one after
 * the other in no fixed order. It never shows a leave that neither of them reports, and it withholds pictures (#6279)
 * exactly while one of them does.
 */
class ChatLeaveProjectionTest {
    /** One record's word about the user's place in the chat. */
    private data class Leave(
        val membership: SelfMembershipFfi,
        val pending: Boolean = false,
        val blocked: Boolean = false,
    )

    private val joined = Leave(MEMBER)

    /** MDK holds the leave of a last admin back, with the membership it had or already as left. */
    private val heldBack = listOf(Leave(MEMBER, pending = true, blocked = true), Leave(LEFT, pending = true, blocked = true))
    private val everyLeave = heldBack + listOf(joined, Leave(MEMBER, pending = true), Leave(LEFT), Leave(REMOVED))

    /** The two flags of a leave belong together, so whatever the row and the group say, they come from one of them. */
    @Test
    fun theLeaveIsTheWordOfOneRecord() {
        everyLeave.forEach { row ->
            everyLeave.forEach { group ->
                val shown = item(row, group).group
                val reported = listOf(row, group).map { it.pending to it.blocked }
                assertTrue("$row, $group", (shown.leaveRequestPending to shown.leaveBlocked) in reported)
            }
        }
    }

    /** Pictures are withheld exactly while the row or the group says so. */
    @Test
    fun picturesAreWithheldWhileOneRecordSaysSo() {
        everyLeave.forEach { row ->
            everyLeave.forEach { group ->
                val expected = row(row).withholdsPictures || group(group).withholdsPictures
                assertEquals("$row, $group", expected, item(row, group).group.withholdsPictures)
            }
        }
    }

    /** Entering a held-back leave and taking it back, with either record first, never reads as leaving or as left. */
    @Test
    fun aHeldBackLeaveNeverReadsAsUnderWayOrDone() {
        heldBack.forEach { held ->
            listOf(held to joined, joined to held, held to held).forEach { (row, group) ->
                val status = chatRowMembershipStatus(item(row, group), ACCOUNT_HEX)
                assertTrue("$row, $group", status == null || status == R.string.group_leave_blocked)
            }
        }
    }

    /** A chat opened from the list while its row is ahead already knows that the leave is held back. */
    @Test
    fun theRowAloneCanSayThatTheLeaveIsHeldBack() {
        heldBack.forEach { held -> assertTrue("$held", item(held, joined).group.leaveBlocked) }
    }

    /** The chat as the list shows it, when MDK's row says [row] and its group record says [group]. */
    private fun item(
        row: Leave,
        group: Leave,
    ): ChatListItem = chatListItemFromProjection(row(row), group = group(group), activeAccountIdHex = ACCOUNT_HEX)

    /** MDK's row with [leave]. */
    private fun row(leave: Leave): ChatListRowFfi =
        chatRow(GROUP).copy(
            selfMembership = leave.membership,
            leaveRequestPending = leave.pending,
            leaveBlocked = leave.blocked,
        )

    /** MDK's group record with [leave]. */
    private fun group(leave: Leave): AppGroupRecordFfi =
        ShotsFixtures
            .group(GROUP, "Book club", admins = listOf(ACCOUNT_HEX), nostrGroupIdHex = "22".repeat(32))
            .copy(
                selfMembership = leave.membership,
                leaveRequestPending = leave.pending,
                leaveBlocked = leave.blocked,
            )

    private companion object {
        val GROUP = "44".repeat(32)
    }
}
