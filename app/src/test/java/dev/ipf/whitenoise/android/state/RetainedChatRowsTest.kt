package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.ui.share.chatRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The rows of the chat list answer for downloads that wait after a row has gone (#6279), so a chat that withholds its
 * pictures keeps that answer until MDK says otherwise.
 */
class RetainedChatRowsTest {
    private val rows = RetainedChatRows()

    /** The row MDK sent last decides, and a chat without a row has no answer. */
    @Test
    fun theLastRowDecides() {
        assertNull(rows.withholdsPictures(CHAT))
        rows[CHAT] = row(SelfMembershipFfi.MEMBER)
        assertEquals(false, rows.withholdsPictures(CHAT))
        rows[CHAT] = row(SelfMembershipFfi.REMOVED)
        assertEquals(true, rows.withholdsPictures(CHAT))
        rows[CHAT] = row(SelfMembershipFfi.MEMBER)
        assertEquals(false, rows.withholdsPictures(CHAT))
    }

    /** The row can leave the loaded part of the list, or be deleted. Only a chat that withholds is remembered. */
    @Test
    fun aWithheldAnswerOutlivesItsRow() {
        rows.putAll(mapOf(CHAT to row(SelfMembershipFfi.LEFT), OTHER to row(SelfMembershipFfi.MEMBER)))
        rows.remove(CHAT)
        rows.remove(OTHER)
        assertEquals(true, rows.withholdsPictures(CHAT))
        assertNull(rows.withholdsPictures(OTHER))

        rows.replace { rows[OTHER] = row(SelfMembershipFfi.MEMBER) }
        assertEquals(true, rows.withholdsPictures(CHAT))
        rows.replace { rows[CHAT] = row(SelfMembershipFfi.MEMBER) }
        assertEquals("a new row replaces it", false, rows.withholdsPictures(CHAT))
    }

    /** A chat that was deleted on this device withholds its pictures, whatever its last row said. */
    @Test
    fun aDeletedChatIsWithheld() {
        rows[CHAT] = row(SelfMembershipFfi.MEMBER)
        rows.withholdDeleted(CHAT)
        rows.remove(CHAT)
        assertEquals(true, rows.withholdsPictures(CHAT))
    }

    /** MDK's next group record speaks for a chat without a row, and never against the row of another one. */
    @Test
    fun aNewRecordReplacesOnlyTheAnswerOfAChatWithoutARow() {
        rows[CHAT] = row(SelfMembershipFfi.LEFT)
        rows[OTHER] = row(SelfMembershipFfi.LEFT)
        rows.remove(CHAT)
        rows.yieldToRecords(listOf(CHAT, OTHER))
        assertNull(rows.withholdsPictures(CHAT))
        assertEquals(true, rows.withholdsPictures(OTHER))
    }

    /** While a new list is filled in, a chat that is in both never loses its answer. */
    @Test
    fun aNewListAnswersOnlyOnceItIsComplete() {
        rows[CHAT] = row(SelfMembershipFfi.MEMBER)
        rows.replace {
            assertEquals(false, rows.withholdsPictures(CHAT))
            rows[CHAT] = row(SelfMembershipFfi.LEFT)
        }
        assertEquals(true, rows.withholdsPictures(CHAT))
    }

    /** Another account's list starts without any answer. */
    @Test
    fun clearingForgetsEverything() {
        rows[CHAT] = row(SelfMembershipFfi.LEFT)
        rows.clear()
        assertNull(rows.withholdsPictures(CHAT))
    }

    /** A row of a chat in which the user has [membership]. */
    private fun row(membership: SelfMembershipFfi): ChatListRowFfi = chatRow(CHAT).copy(selfMembership = membership)

    private companion object {
        val CHAT = "44".repeat(32)
        val OTHER = "55".repeat(32)
    }
}
