package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.ui.common.SearchTypingPause
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.measureTime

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

    /** The first letter and a repeated query wait for nothing; a changed query waits what the typing pause decides. */
    @Test fun onlyChangedQueriesWait() =
        runTest {
            val clock = testScheduler.timeSource
            val pause = SearchTypingPause(clock)
            assertEquals(0L, pause.recipientMillisBefore("a"))
            assertEquals(0L, pause.recipientMillisBefore("a"))
            assertEquals(USER_SEARCH_LONGEST_PAUSE_MILLIS, pause.recipientMillisBefore("al"))
            delay(USER_SEARCH_LONGEST_PAUSE_MILLIS)
            assertEquals(0L, pause.recipientMillisBefore("al"))
            assertEquals(Duration.ZERO, clock.measureTime { pause.measure { } })
        }

    /** A full result may have stopped early, so it sets the wait only while unknown and otherwise only lengthens it. */
    @Test fun aFullDeviceResultOnlyLengthensTheWait() =
        runTest {
            val pause = SearchTypingPause(testScheduler.timeSource)
            pause.recipientMillisBefore("a")
            val full = DEVICE_SEARCH_LIMIT.toInt()
            listOf(
                Triple(90L, full, 90L),
                Triple(200L, full - 1, 200L),
                Triple(10L, full, 200L),
                Triple(250L, full, 250L),
                Triple(100L, full - 1, 100L),
            ).forEachIndexed { index, (read, rows, wait) ->
                pause.measureDeviceSearch {
                    delay(read)
                    List(rows) { it }
                }
                assertEquals("read $index", wait, pause.recipientMillisBefore("al$index"))
            }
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
