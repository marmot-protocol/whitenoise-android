package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientSearchFollowsTest {
    /** Several keystrokes share one follow read, which starts before the first of them awaits it. */
    @Test fun followsAreReadOncePerOpen() =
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
    @Test fun failedFollowReadIsEmpty() =
        runTest {
            val follows = RecipientSearchFollows(this) { error("offline") }
            assertTrue(follows.await().isEmpty())
        }

    /** The first query and the first character wait for nothing; a changed query waits out the debounce. */
    @Test fun onlyChangedQueriesDebounce() {
        assertEquals(0L, recipientSearchDebounceMillis("", "a"))
        assertEquals(0L, recipientSearchDebounceMillis("a", "a"))
        assertEquals(USER_SEARCH_DEBOUNCE_MILLIS, recipientSearchDebounceMillis("a", "al"))
    }

    /** A follow change re-reads the on-device rows, so they decide the follow state of a directory result. */
    @Test fun directoryRowKeepsTheFollowStateReadOnThisDevice() {
        val bob = RecipientSearch.Candidate("b".repeat(64), "Bob", "npub1bob")
        val carol = RecipientSearch.Candidate("c".repeat(64), "Carol", "npub1carol", isFollowing = true)
        val fresh = bob.copy(displayName = "Bob (new name)")
        val rows = withDirectoryResults(listOf(bob.copy(isFollowing = true)), listOf(fresh, carol))
        val expected = listOf(fresh.copy(isFollowing = true), carol.copy(isDirectoryOnly = true))
        assertEquals("both were looked up", expected.map { it.copy(isLookedUp = true) }, rows)
        assertFalse(withDirectoryResults(listOf(bob), listOf(fresh.copy(isFollowing = true))).single().isFollowing)
        assertFalse(withDirectoryResults(emptyList(), listOf(carol), followsUnchanged = false).single().isFollowing)
    }

    /** A person MDK stored during the lookup is still a directory result when this device is searched again. */
    @Test fun storedDirectoryPersonDoesNotBecomeKnown() {
        val bob = RecipientSearch.Candidate("b".repeat(64), "Bob", "npub1bob")
        val carol = RecipientSearch.Candidate("c".repeat(64), "Carol", "npub1carol")
        val rows = withDirectoryResults(listOf(carol, bob), listOf(carol), listedBefore = setOf(bob.accountIdHex))
        assertEquals(mapOf("Carol" to true, "Bob" to false), rows.associate { it.displayName to it.isDirectoryOnly })
        val retrying = withDirectoryResults(listOf(carol, bob), emptyList(), listedBefore = setOf(bob.accountIdHex))
        assertEquals(listOf(carol.copy(isDirectoryOnly = true), bob), retrying)
        assertEquals(listOf(carol, bob), withDirectoryResults(listOf(carol, bob), emptyList()))
    }
}
