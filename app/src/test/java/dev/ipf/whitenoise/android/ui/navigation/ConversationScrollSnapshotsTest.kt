package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.ui.conversation.ConversationScrollSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Scroll positions of recently left conversations are restored, while the map stays bounded. */
class ConversationScrollSnapshotsTest {
    private fun snapshot(index: Int) =
        ConversationScrollSnapshot(
            firstVisibleItemIndex = index,
            firstVisibleItemScrollOffset = 0,
            anchorItemId = "message:$index",
            anchorMessageIdHex = "$index",
        )

    /** Saving past the capacity drops the position saved longest ago and keeps the recent ones. */
    @Test
    fun savingPastTheCapacityDropsTheOldestSave() {
        val snapshots = ConversationScrollSnapshots(capacity = 3)
        (1..4).forEach { snapshots["chat-$it"] = snapshot(it) }

        assertEquals(3, snapshots.size)
        assertNull(snapshots["chat-1"])
        assertEquals(snapshot(4), snapshots["chat-4"])
        assertEquals(snapshot(2), snapshots["chat-2"])
    }

    /** Saving a chat again refreshes it, so the chat left most recently is the last to be dropped. */
    @Test
    fun resavingAChatKeepsItAheadOfOlderOnes() {
        val snapshots = ConversationScrollSnapshots(capacity = 2)
        snapshots["a"] = snapshot(1)
        snapshots["b"] = snapshot(2)
        snapshots["a"] = snapshot(3)
        snapshots["c"] = snapshot(4)

        assertNull(snapshots["b"])
        assertEquals(snapshot(3), snapshots["a"])
        assertEquals(snapshot(4), snapshots["c"])
    }

    /** Removing and clearing forget the saved order too, so a later save is not evicted by a stale slot. */
    @Test
    fun removeAndClearForgetTheirEntries() {
        val snapshots = ConversationScrollSnapshots(capacity = 2)
        snapshots["a"] = snapshot(1)
        snapshots["b"] = snapshot(2)
        snapshots.remove("a")
        snapshots["c"] = snapshot(3)
        assertEquals(snapshot(2), snapshots["b"])
        assertEquals(snapshot(3), snapshots["c"])

        snapshots.clear()
        assertTrue(snapshots.isEmpty())
        snapshots["d"] = snapshot(4)
        snapshots["e"] = snapshot(5)
        assertEquals(2, snapshots.size)
    }
}
