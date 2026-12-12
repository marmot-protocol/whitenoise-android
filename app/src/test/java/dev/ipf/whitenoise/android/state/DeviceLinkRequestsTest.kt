package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.MarmotKitException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Link requests are read across profiles, announced in one notice, opened only by a tap and never answered here. */
class DeviceLinkRequestsTest {
    private fun opened(req: DeviceLinkRequest) = DeviceLinkRequestQueue().offer(listOf(req)).open(req, blocked = false)

    private fun watcher(
        owns: () -> Boolean = { true },
        canPresentOutcome: (String) -> Boolean = { true },
        read: suspend (String) -> DeviceLinkSnapshotFfi,
    ) = DeviceLinkRequestWatcher(readSnapshot = read, owns = owns, canPresentOutcome = canPresentOutcome)

    @Test
    fun onlyUnsettledPromptsAreOpen() {
        val open =
            listOf(
                DeviceLinkPromptStateFfi.Preparing,
                DeviceLinkPromptStateFfi.Comparing(emptyList()),
                DeviceLinkPromptStateFfi.CompetingRequests,
                DeviceLinkPromptStateFfi.RateLimited(1u),
                DeviceLinkPromptStateFfi.CannotLink(emptyList()),
                DeviceLinkPromptStateFfi.UpdateNewDevice,
                DeviceLinkPromptStateFfi.UpdateThisDevice,
                DeviceLinkPromptStateFfi.TooManyDevices,
                DeviceLinkPromptStateFfi.Linking,
            )
        val settled = listOf(DeviceLinkPromptStateFfi.Linked, DeviceLinkPromptStateFfi.AddedElsewhere("a", "b"), ENDED)
        open.forEach { assertTrue(it.toString(), it.isOpen()) }
        settled.forEach { assertFalse(it.toString(), it.isOpen()) }
    }

    @Test
    fun requestsSpanProfilesOldestFirst() {
        val requests =
            deviceLinkRequests(
                mapOf(
                    "b" to snap(prompt("b1", 30u), prompt("b2", 5u, DeviceLinkPromptStateFfi.Linked)),
                    "a" to snap(prompt("a1", 20u), prompt("a2", 10u)),
                ),
            )
        assertEquals(
            listOf(
                req("b", "b2", 5, open = false),
                req("a", "a2", 10),
                req("a", "a1", 20),
                req("b", "b1", 30),
            ),
            requests,
        )
    }

    @Test
    fun noRequestIsPresentedWithoutATap() {
        val open = req("a", "p1", 10, comparing = true)
        val queue = DeviceLinkRequestQueue().offer(listOf(req("a", "p0", 5, open = false), open))
        assertNull(queue.presented)
        assertEquals(open, queue.notice)
    }

    @Test
    fun anOpenedRequestIsNotReplacedByAnotherOne() {
        val first = req("a", "p1", 10)
        val older = req("b", "p0", 1)
        val presented = opened(first)
        val afterOlderArrives = presented.offer(listOf(older, first))
        assertEquals(first, presented.presented)
        assertEquals(first, afterOlderArrives.presented)
        assertEquals(first, afterOlderArrives.open(older, blocked = false).presented)
        assertEquals(older, afterOlderArrives.notice)
    }

    @Test
    fun aSettledRequestIsNotAnnouncedOrOpened() {
        val settled = req("a", "p1", 10, open = false)
        val queue = DeviceLinkRequestQueue().offer(listOf(settled))
        assertNull(queue.notice)
        assertNull(queue.open(settled, blocked = false).presented)
    }

    @Test
    fun anOpenedRequestStaysThroughToItsOutcome() {
        val request = req("a", "p1", 10)
        val closed = request.copy(open = false)
        assertEquals(closed, opened(request).offer(listOf(closed)).presented)
    }

    @Test
    fun nothingOpensWhileBlocked() {
        val request = req("a", "p1", 10)
        val blocked = DeviceLinkRequestQueue().offer(listOf(request)).open(request, blocked = true)
        assertNull(blocked.presented)
        assertEquals(request, blocked.notice)
        assertEquals(request, blocked.open(request, blocked = false).presented)
    }

    @Test
    fun closingReturnsTheRequestToTheNotice() {
        val request = req("a", "p1", 10)
        val presented = opened(request)
        val closed = presented.close().offer(listOf(request.copy(comparing = true)))
        assertNull(presented.notice)
        assertNull(closed.presented)
        assertEquals(request.copy(comparing = true), closed.notice)
    }

    @Test
    fun puttingTheNoticeOffHidesThatRequestUntilMdkDropsIt() {
        val first = req("a", "p1", 10)
        val second = req("a", "p2", 20)
        val queue = DeviceLinkRequestQueue().offer(listOf(first, second))
        val dismissed = queue.dismiss(first).offer(listOf(first.copy(comparing = true), second))
        val dropped = dismissed.offer(listOf(second))
        assertEquals(first, queue.notice)
        assertEquals(second, dismissed.notice)
        assertNull(dismissed.presented)
        assertEquals(setOf("a" to "p1"), dismissed.dismissed)
        assertTrue(dropped.dismissed.isEmpty())
    }

    @Test
    fun manyRequestsMakeOneNoticeWithARepeatedOneFirst() {
        val older = req("a", "p1", 10)
        val repeated = req("b", "p2", 20, repeated = true)
        assertEquals(repeated, DeviceLinkRequestQueue().offer(listOf(older, repeated)).notice)
        assertEquals(older, DeviceLinkRequestQueue().offer(listOf(older, repeated.copy(repeated = false))).notice)
    }

    @Test
    fun aComparisonNeverOpensByItself() =
        runTest {
            var state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing
            val w = watcher { snap(prompt("p", 1u, state)) }
            w.reread("a")
            assertNull(w.queue.presented)
            w.open(w.queue.notice!!)
            w.close()
            state = DeviceLinkPromptStateFfi.Comparing(emptyList())
            w.reread("a")
            assertNull(w.queue.presented)
            assertTrue(w.queue.notice?.comparing == true)
        }

    @Test
    fun theWatcherOpensNothingWhileBlocked() =
        runTest {
            val w = watcher { snap(prompt("p", 1u)) }
            w.blocked = true
            w.reread("a")
            val notice = w.queue.notice!!
            w.open(notice)
            assertNull(w.queue.presented)
            w.blocked = false
            w.open(notice)
            assertEquals("p", w.queue.presented?.promptId)
        }

    @Test
    fun anIgnoredOtherProfileRequestStaysQuiet() =
        runTest {
            var state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing
            val w = watcher(canPresentOutcome = { false }) { snap(prompt("p", 1u, state)) }
            w.reread("other")
            w.dismiss(w.queue.notice!!)
            state = DeviceLinkPromptStateFfi.Comparing(emptyList())
            w.reread("other")
            assertNull(w.queue.presented)
            assertNull(w.queue.notice)
        }

    @Test
    fun otherProfileNoticeEndsWhenTheRequestSettles() =
        runTest {
            var first: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing
            val w =
                watcher(canPresentOutcome = { it == "mine" }) { ref ->
                    if (ref == "other") snap(prompt("p", 1u, first)) else snap(prompt("next", 2u))
                }
            w.refresh(listOf("other", "mine"))
            assertEquals("other", w.queue.notice?.accountRef)
            w.open(w.queue.notice!!)
            first = ENDED
            w.reread("other")
            assertNull(w.queue.presented)
            assertEquals("next", w.queue.notice?.promptId)
        }

    @Test
    fun aRequestMdkDroppedIsNoLongerPresented() {
        assertNull(opened(req("a", "p1", 10)).offer(emptyList()).presented)
    }

    @Test
    fun theWatcherReadsEveryProfile() =
        runTest {
            val reads = mutableListOf<String>()
            val w =
                watcher { account ->
                    reads += account
                    if (account == "b") snap(prompt("b1", 5u)) else snap(prompt("a1", 10u))
                }
            w.refresh(listOf("a", "b"))
            assertEquals(listOf("a", "b"), reads)
            assertNull(w.queue.presented)
            assertEquals(req("b", "b1", 5), w.queue.notice)
            w.open(w.queue.notice!!)
            assertEquals("b1", w.presentedPrompt?.promptId)
        }

    @Test
    fun aFailedReadKeepsTheLastSnapshot() =
        runTest {
            var fail = false
            val w = watcher { if (fail) throw MarmotKitException.TransportClosed() else snap(prompt("p1", 10u)) }
            w.refresh(listOf("a"))
            w.open(w.queue.notice!!)
            fail = true
            w.refresh(listOf("a"))
            assertEquals(req("a", "p1", 10), w.queue.presented)
        }

    @Test
    fun aSignedOutProfileIsDropped() =
        runTest {
            val w = watcher { snap(prompt("p1", 10u)) }
            w.refresh(listOf("a"))
            w.refresh(emptyList())
            assertNull(w.queue.notice)
            assertTrue(w.snapshots.isEmpty())
        }

    @Test
    fun aSnapshotReadBeforeWipeCannotRestoreThatProfile() =
        runTest {
            lateinit var w: DeviceLinkRequestWatcher
            var wipeDuringRead = false
            w =
                watcher { account ->
                    if (account == "a" && wipeDuringRead) w.forgetAccount(account)
                    snap(prompt(account, 10u))
                }
            val accounts = listOf("a", "b")
            w.refresh(accounts)
            assertEquals(accounts.toSet(), w.snapshots.keys)
            wipeDuringRead = true
            w.refresh(accounts)
            assertEquals(setOf("b"), w.snapshots.keys)
            assertEquals("b", w.queue.notice?.accountRef)
        }

    @Test
    fun onlyAWatchedProfilesLinkChangeRereads() =
        runTest {
            val reads = mutableListOf<String>()
            val w = watcher { account -> snap().also { reads += account } }
            val accounts = listOf("a", "b")
            w.onEvent(MarmotEventFfi.DeviceLinkChanged("id", "b"), accounts)
            w.onEvent(MarmotEventFfi.DeviceLinkChanged("id", "other"), accounts)
            w.onEvent(MarmotEventFfi.LinkedDevicesChanged("id", "a"), accounts)
            assertEquals(listOf("b"), reads)
        }

    @Test
    fun aReadFinishingAfterTheOwnerChangedIsDropped() =
        runTest {
            var owned = true
            val w = watcher(owns = { owned }) { snap(prompt("p1", 10u)).also { owned = false } }
            w.refresh(listOf("a"))
            assertNull(w.queue.notice)
            assertTrue(w.snapshots.isEmpty())
        }

    @Test
    fun aCommandsSnapshotUpdatesThePrompt() =
        runTest {
            val w = watcher { snap(prompt("p1", 10u)) }
            w.refresh(listOf("a"))
            w.open(w.queue.notice!!)
            val linking = snap(prompt("p1", 10u, DeviceLinkPromptStateFfi.Linking))
            w.accept("a", linking, beforeCommand = w.snapshots["a"])
            assertEquals(DeviceLinkPromptStateFfi.Linking, w.presentedPrompt?.state)
        }

    @Test
    fun aReadBegunBeforeACommandsResultDoesNotReplaceIt() =
        runTest {
            lateinit var w: DeviceLinkRequestWatcher
            val linking = snap(prompt("p1", 10u, DeviceLinkPromptStateFfi.Linking))
            w =
                watcher {
                    w.accept("a", linking, beforeCommand = w.snapshots["a"])
                    snap(prompt("p1", 10u))
                }
            w.refresh(listOf("a"))
            assertEquals(DeviceLinkPromptStateFfi.Linking, w.prompt("a", "p1")?.state)
            w.onEvent(MarmotEventFfi.DeviceLinkChanged("id", "a"), listOf("a"))
            assertEquals(DeviceLinkPromptStateFfi.Linking, w.prompt("a", "p1")?.state)
        }

    @Test
    fun aSettledPromptSurvivesAnOlderCommandAndFailedRead() =
        runTest {
            var current = snap(prompt("p1", 10u))
            var fails = false
            val w = watcher { current.also { check(!fails) } }
            w.refresh(listOf("a"))
            val beforeCommand = w.snapshots["a"]
            current = snap(prompt("p1", 10u, DeviceLinkPromptStateFfi.Linked))
            w.reread("a")
            fails = true
            w.accept("a", snap(prompt("p1", 10u, DeviceLinkPromptStateFfi.Linking)), beforeCommand)
            w.reread("a")
            assertEquals(DeviceLinkPromptStateFfi.Linked, w.prompt("a", "p1")?.state)
        }

    @Test
    fun closingThePresentedRequestAnswersNothing() =
        runTest {
            var reads = 0
            val w = watcher { snap(prompt("p1", 10u)).also { reads++ } }
            w.refresh(listOf("a"))
            w.open(w.queue.notice!!)
            w.close()
            w.blocked = false
            assertNull(w.queue.presented)
            assertEquals("p1", w.queue.notice?.promptId)
            assertEquals(1, reads)
        }

    private companion object {
        val ENDED = DeviceLinkPromptStateFfi.Ended(DeviceLinkEndReasonFfi.TIMED_OUT)

        fun req(
            account: String,
            id: String,
            at: Long,
            open: Boolean = true,
            comparing: Boolean = false,
            repeated: Boolean = false,
        ) = DeviceLinkRequest(account, id, at, open = open, comparing = comparing, repeated = repeated)

        fun prompt(
            id: String,
            requestedAt: ULong,
            state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing,
        ) = testDeviceLinkPrompt(id, requestedAt, state)

        fun snap(vararg p: DeviceLinkPromptFfi) = testDeviceLinkSnapshot(*p)
    }
}
