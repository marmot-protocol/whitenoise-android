package dev.ipf.whitenoise.android.ui

import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.ui.conversation.firstUnreadAfterReadAnchor
import org.junit.Assert.assertEquals
import org.junit.Test

/** Where the unread line goes when the account's own message from another device sits after the read position. */
class UnreadLineOwnDeviceTest {
    /** A message the account sent from another of its devices arrives as received, and never takes the unread line. */
    @Test fun theUnreadLineSkipsTheAccountsOwnMessageFromAnotherDevice() {
        val own = received("own-elsewhere").copy(fromOtherOwnDevice = true)
        val timeline = listOf(received("old-unread"), received("read"), own, received("new-1"))
        assertEquals("new-1", firstUnreadAfterReadAnchor("old-unread", "read", timeline))
        assertEquals(null, firstUnreadAfterReadAnchor("old-unread", "read", timeline.take(3)))
    }

    /** A received chat message with [id]. */
    private fun received(id: String): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                StateRecords.messageRecord(
                    messageIdHex = id,
                    sender = "bob",
                    plaintext = "text-$id",
                ),
            status = MessageStatus.Received,
        )
}
