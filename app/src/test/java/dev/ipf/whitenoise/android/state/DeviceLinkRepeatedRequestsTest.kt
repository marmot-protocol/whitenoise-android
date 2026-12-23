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

/** A request refused within the hour, beside another one, stops Link being offered on that profile. */
class DeviceLinkRepeatedRequestsTest {
    /** Refused and mismatched requests count, waiting ones count beside them, and everyday endings never do. */
    @Test
    fun onlyRefusedAndWaitingRequestsCount() {
        val waiting = listOf(DeviceLinkPromptStateFfi.Preparing, DeviceLinkPromptStateFfi.Comparing(emptyList()))
        val refused =
            listOf(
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
        waiting.forEach { assertEquals(it.toString(), true to false, it.isWaiting() to it.isRefused()) }
        refused.forEach { assertEquals(it.toString(), false to true, it.isWaiting() to it.isRefused()) }
        other.forEach { assertEquals(it.toString(), false to false, it.isWaiting() to it.isRefused()) }
    }

    /** Requests that only wait side by side are not repeated. One refused among them is, on that profile alone. */
    @Test
    fun aRequestBesideARefusedOneIsRepeated() {
        val waiting = mapOf("a" to snapshot(prompt("p1"), prompt("p2")))
        val refused = mapOf("a" to snapshot(prompt("p1", differ), prompt("p2")), "b" to snapshot(prompt("q", differ)))
        assertTrue(repeated(emptyMap(), waiting).isEmpty())
        assertEquals(setOf("a"), repeated(emptyMap(), refused))
    }

    /** Trying again after a request timed out is not a warning sign. */
    @Test
    fun retryingAfterATimeOutIsNotRepeated() {
        val timedOut = mapOf("a" to snapshot(prompt("p1", ended(DeviceLinkEndReasonFfi.TIMED_OUT)), prompt("p2")))
        assertTrue(repeated(emptyMap(), timedOut).isEmpty())
    }

    /** A refused request MDK no longer lists still counts, so the next request is repeated. */
    @Test
    fun aRefusedRequestStillCountsOnceDropped() {
        val seen = refusedLinkRequests(emptyMap(), mapOf("a" to snapshot(prompt("p1", differ))), NOW)
        assertEquals(setOf("a"), repeated(seen, mapOf("a" to snapshot(prompt("p2")))))
    }

    /** A refusal stops counting if the request turns out approved, so a later request is offered normally. */
    @Test
    fun aLinkedRequestStopsCounting() {
        val seen = mapOf("a" to mapOf("p1" to NOW))
        val linking = mapOf("a" to snapshot(prompt("p1", DeviceLinkPromptStateFfi.Linking), prompt("p2")))
        assertTrue(repeated(seen, linking).isEmpty())
    }

    /** A request refused more than an hour ago no longer counts. */
    @Test
    fun anHourOldRefusalNoLongerCounts() {
        val seen = mapOf("a" to mapOf("p1" to NOW - REPEATED_LINK_REQUEST_WINDOW_MS))
        val snapshots = mapOf("a" to snapshot(prompt("p2")))
        assertTrue(repeated(seen, snapshots).isEmpty())
        assertEquals(setOf("a"), repeated(mapOf("a" to mapOf("p1" to NOW - 1L)), snapshots))
    }

    /** A profile that is no longer watched is forgotten. */
    @Test
    fun anUnwatchedProfileIsForgotten() {
        assertTrue(refusedLinkRequests(mapOf("a" to mapOf("p1" to NOW)), emptyMap(), NOW).isEmpty())
    }

    /** A request that expired while the app was closed is gone at the next read, and that is not a refusal. */
    @Test
    fun retryingAfterAnUnseenExpiryIsNotRepeated() =
        runTest {
            var prompts = listOf(prompt("p1"))
            val watcher =
                DeviceLinkRequestWatcher(readSnapshot = { snapshot(*prompts.toTypedArray()) }, nowMs = { NOW })
            watcher.reread("a")
            prompts = listOf(prompt("p2"))
            watcher.reread("a")
            assertFalse(watcher.queue.notice!!.repeated)
        }

    /** A refusal that MDK never applied leaves one request waiting, which is not repeated on its own. */
    @Test
    fun aFailedRefusalAloneIsNotRepeated() =
        runTest {
            val watcher = DeviceLinkRequestWatcher(readSnapshot = { snapshot(prompt("p1")) }, nowMs = { NOW })
            watcher.reread("a")
            watcher.refuse(watcher.queue.notice!!)
            watcher.reread("a")
            assertFalse(watcher.queue.notice!!.repeated)
        }

    /** Two requests that both still wait are not repeated, even when one refusal hasn't reached MDK. */
    @Test
    fun aFailedRefusalBesideAWaitingRequestIsNotRepeated() =
        runTest {
            val watcher =
                DeviceLinkRequestWatcher(readSnapshot = { snapshot(prompt("p1"), prompt("p2")) }, nowMs = { NOW })
            watcher.reread("a")
            watcher.refuse(watcher.queue.requests.first())
            watcher.reread("a")
            assertTrue(watcher.queue.requests.none { it.repeated })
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
            watcher.refuse(watcher.queue.notice!!)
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
            watcher.refuse(watcher.queue.notice!!)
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
        ) = repeatedLinkRequestAccounts(refusedLinkRequests(before, snapshots, NOW), snapshots)

        val differ = ended(DeviceLinkEndReasonFfi.CODES_DIFFER)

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
