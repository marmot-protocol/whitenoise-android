package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A second unanswered or declined request on one profile within an hour stops Link being offered there. */
class DeviceLinkRepeatedRequestsTest {
    /** Waiting, refused and mismatched requests count; everyday endings and anything approved do not. */
    @Test
    fun onlyWaitingAndRefusedRequestsCountAsUnanswered() {
        val unanswered =
            listOf(
                DeviceLinkPromptStateFfi.Preparing,
                DeviceLinkPromptStateFfi.Comparing(emptyList()),
                ended(DeviceLinkEndReasonFfi.CANCELLED),
                ended(DeviceLinkEndReasonFfi.CODES_DIFFER),
                ended(DeviceLinkEndReasonFfi.VERIFICATION_FAILED),
                ended(DeviceLinkEndReasonFfi.REJECTED),
            )
        val other =
            listOf(
                DeviceLinkPromptStateFfi.CompetingRequests,
                DeviceLinkPromptStateFfi.RateLimited(1u),
                DeviceLinkPromptStateFfi.CannotLink(emptyList()),
                DeviceLinkPromptStateFfi.UpdateNewDevice,
                DeviceLinkPromptStateFfi.UpdateThisDevice,
                DeviceLinkPromptStateFfi.TooManyDevices,
                DeviceLinkPromptStateFfi.Linking,
                DeviceLinkPromptStateFfi.Linked,
                DeviceLinkPromptStateFfi.AddedElsewhere("a", "b"),
                ended(DeviceLinkEndReasonFfi.TIMED_OUT),
                ended(DeviceLinkEndReasonFfi.CANCELLED_ELSEWHERE),
                ended(DeviceLinkEndReasonFfi.CANNOT_LINK),
                ended(DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE),
                ended(DeviceLinkEndReasonFfi.LINK_FAILED),
                ended(DeviceLinkEndReasonFfi.ANSWERED_ELSEWHERE),
            )
        unanswered.forEach { assertTrue(it.toString(), it.isUnanswered()) }
        other.forEach { assertFalse(it.toString(), it.isUnanswered()) }
    }

    /** Requests that only wait side by side are not repeated. One refused among them is, on that profile alone. */
    @Test
    fun aRequestBesideARefusedOneIsRepeated() {
        val differ = ended(DeviceLinkEndReasonFfi.CODES_DIFFER)
        val waiting = mapOf("a" to snapshot(prompt("p1"), prompt("p2")))
        val refused = mapOf("a" to snapshot(prompt("p1", differ), prompt("p2")), "b" to snapshot(prompt("q", differ)))
        assertTrue(repeated(emptyMap(), waiting).isEmpty())
        assertEquals(setOf("a"), repeated(emptyMap(), refused))
    }

    /** Trying again after a request timed out is not a warning sign. */
    @Test
    fun retryingAfterATimeOutIsNotRepeated() {
        val seen = unansweredLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1"))), NOW)
        val timedOut = mapOf("a" to snapshot(prompt("p1", ended(DeviceLinkEndReasonFfi.TIMED_OUT))))
        val after = unansweredLinkRequests(seen, timedOut, NOW)
        assertTrue(repeated(after, mapOf("a" to snapshot(prompt("p2")))).isEmpty())
    }

    /** A declined request leaves MDK's list at once but still counts, so the next request is repeated. */
    @Test
    fun aDeclinedRequestStillCounts() {
        val seen = unansweredLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1"))), NOW)
        val declined = unansweredLinkRequests(seen, mapOf("a" to snapshot()), NOW + 1_000L)
        assertEquals(setOf("a"), repeated(declined, mapOf("a" to snapshot(prompt("p2")))))
    }

    /** A request the user linked stops counting, so a later request for another device is offered normally. */
    @Test
    fun aLinkedRequestStopsCounting() {
        val seen = unansweredLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1"))), NOW)
        val linking =
            unansweredLinkRequests(seen, mapOf("a" to snapshot(prompt("p1", DeviceLinkPromptStateFfi.Linking))), NOW)
        assertTrue(repeated(linking, mapOf("a" to snapshot(prompt("p2")))).isEmpty())
    }

    /** A request first seen more than an hour ago no longer counts. */
    @Test
    fun anHourOldRequestNoLongerCounts() {
        val seen = unansweredLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1"))), NOW)
        val later = NOW + REPEATED_LINK_REQUEST_WINDOW_MS
        val snapshots = mapOf("a" to snapshot(prompt("p2")))
        val next = unansweredLinkRequests(seen, snapshots, later)
        assertTrue(repeatedLinkRequestAccounts(next, snapshots).isEmpty())
        assertEquals(setOf("p2"), next["a"]?.keys)
    }

    /** A profile that is no longer watched is forgotten. */
    @Test
    fun anUnwatchedProfileIsForgotten() {
        val seen = unansweredLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1"), prompt("p2"))), NOW)
        assertTrue(unansweredLinkRequests(seen, emptyMap(), NOW).isEmpty())
    }

    /**
     * Through the watcher: a request declined and then a second one makes that second request repeated, it takes the
     * one notice, and an approval already under way is not marked.
     */
    @Test
    fun theWatcherMarksRepeatedRequestsFromMdkSnapshots() =
        runTest {
            var now = NOW
            var prompts = listOf(prompt("p1"))
            val watcher =
                DeviceLinkRequestWatcher(readSnapshot = { snapshot(*prompts.toTypedArray()) }, nowMs = { now })
            watcher.reread("a")
            assertFalse(watcher.queue.notice!!.repeated)
            prompts = emptyList()
            watcher.reread("a")
            assertNull(watcher.queue.notice)
            now += 10 * 60 * 1000L
            prompts = listOf(prompt("p2", DeviceLinkPromptStateFfi.Comparing(emptyList())))
            watcher.reread("a")
            assertTrue(watcher.queue.notice!!.repeated)
            prompts = listOf(prompt("p2", DeviceLinkPromptStateFfi.Linking))
            watcher.reread("a")
            assertFalse(
                watcher.queue.requests
                    .single()
                    .repeated,
            )
        }

    /** A second request during an open comparison leaves it alone; declining that one turns it into the warning. */
    @Test
    fun anOpenComparisonTurnsRepeatedWhenAnotherRequestIsDeclined() =
        runTest {
            var prompts = listOf(prompt("p1", DeviceLinkPromptStateFfi.Comparing(emptyList())))
            val watcher =
                DeviceLinkRequestWatcher(readSnapshot = { snapshot(*prompts.toTypedArray()) }, nowMs = { NOW })
            watcher.reread("a")
            watcher.open(watcher.queue.notice!!)
            assertFalse(watcher.queue.presented!!.repeated)
            prompts = prompts + prompt("p2")
            watcher.reread("a")
            assertFalse(watcher.queue.presented!!.repeated)
            assertEquals("p2", watcher.queue.notice?.promptId)
            prompts = prompts.take(1)
            watcher.reread("a")
            assertEquals("p1", watcher.queue.presented?.promptId)
            assertTrue(watcher.queue.presented!!.repeated)
        }

    private companion object {
        const val NOW = 5_000_000L

        /** The repeated profiles once [snapshots] are read after [before]. */
        fun repeated(
            before: Map<String, Map<String, Long>>,
            snapshots: Map<String, DeviceLinkSnapshotFfi>,
        ) = repeatedLinkRequestAccounts(unansweredLinkRequests(before, snapshots, NOW), snapshots)

        fun ended(reason: DeviceLinkEndReasonFfi) = DeviceLinkPromptStateFfi.Ended(reason)

        fun prompt(
            id: String,
            state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing,
        ) = DeviceLinkPromptFfi(promptId = id, slotIdHex = null, requestedAt = 1u, state = state)

        fun snapshot(vararg prompts: DeviceLinkPromptFfi) =
            DeviceLinkSnapshotFfi(
                newDevice = null,
                prompts = prompts.toList(),
                moves = emptyList(),
            )
    }
}
