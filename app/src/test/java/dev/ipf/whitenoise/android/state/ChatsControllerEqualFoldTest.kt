package dev.ipf.whitenoise.android.state

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

/** A group record identical to the folded one must not copy the account map or bump the forward-target revision. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatsControllerEqualFoldTest {
    /** An equal record leaves the map instance and the revision alone; a changed one still publishes both. */
    @Test
    fun equalRecordSkipsMapCopyAndRevisionBump() {
        val data = InviteAcceptanceTestData
        val chats = ChatsController(data.appState(), data.ACCOUNT) { _, _ -> emptyList() }
        val record = data.group(false, data.OLD_WELCOME)
        try {
            chats.foldGroupRecordForTest(record)
            flush()
            val map = chats.groupRecordsById
            val revision = chats.forwardTargetsRevision

            chats.foldGroupRecordForTest(record.copy())
            flush()
            assertSame(map, chats.groupRecordsById)
            assertEquals(revision, chats.forwardTargetsRevision)

            chats.foldGroupRecordForTest(record.copy(name = "Renamed"))
            flush()
            assertNotEquals(map, chats.groupRecordsById)
            assertNotEquals(revision, chats.forwardTargetsRevision)
        } finally {
            chats.onCleared()
        }
    }

    private fun flush() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(FLUSH_MS))

    private companion object {
        const val FLUSH_MS = 64L
    }
}
