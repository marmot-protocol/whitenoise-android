package dev.ipf.whitenoise.android.ui.chats.newchat

import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientSearchFollowsTest {
    /** Several keystrokes share one follow read, which starts before the first of them awaits it. */
    @Test
    fun followsAreReadOncePerOpen() =
        runTest {
            var reads = 0
            val follows = 
                RecipientSearchFollows(this) {
                    reads++
                    listOf(" ALICE ")
                }
            follows.prefetch()
            runCurrent()
            assertEquals(1, reads)
            repeat(3) { assertEquals(setOf("alice"), follows.await()) }
            follows.prefetch()
            assertEquals(1, reads)
        }

    /** A failed follow read is an empty list, not a failed search. */
    @Test
    fun failedFollowReadIsEmpty() =
        runTest {
            val follows = RecipientSearchFollows(this) { error("offline") }
            assertTrue(follows.await().isEmpty())
        }

    /** The first query and the first character wait for nothing; a changed query waits out the debounce. */
    @Test
    fun onlyChangedQueriesDebounce() {
        assertEquals(0L, recipientSearchDebounceMillis("", "a"))
        assertEquals(0L, recipientSearchDebounceMillis("a", "a"))
        assertEquals(USER_SEARCH_DEBOUNCE_MILLIS, recipientSearchDebounceMillis("a", "al"))
    }
}
