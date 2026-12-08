package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Jump to newest against a history page already in flight (#4863). A page request that is still running answers
 * "no progress" without trying, so the tap's tail preparation must wait that page out and try the window again,
 * instead of reading the busy answer as a finished page and dropping the tap.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationJumpToNewestPagingCoverageTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var controller: ConversationController? = null

    /** Cancels the test's coroutines and releases the controller after each case. */
    @After
    fun release() {
        scope.cancel()
        controller?.onCleared()
    }

    /**
     * The tap's return to the latest goes first, MDK does not answer it, and an older page queued behind it is still
     * running when the tap falls back to paging newer. The same tap waits for that page, returns the window to the
     * latest, and reaches the newest edge.
     */
    @Test
    fun aJumpAheadOfAHistoryPageInFlightStillReachesTheNewestEdge() {
        val (conversation, subscription) = parkedConversation()
        val held = holdPageBehindJump(conversation, subscription, wanted = { true })
        held.releasePage.complete(Unit)
        held.awaitBoth()
        assertTrue("the same tap must reach the newest edge", held.jump.result())
        assertEquals(2, subscription.returnToLatestCallCount)
        assertFalse(conversation.hasMoreAfterTimeline)
        assertTrue(conversation.window.followsLatest)
    }

    /**
     * A reader who takes over while the tap waits for the page in flight, by dragging or by a newer navigation, keeps
     * the window where it is: the walk stops after the wait instead of returning the window to the latest again.
     */
    @Test
    fun aJumpWhoseReaderTookOverDuringTheWaitLeavesTheWindowAlone() {
        val (conversation, subscription) = parkedConversation()
        val wanted = AtomicBoolean(true)
        val held = holdPageBehindJump(conversation, subscription, wanted::get)
        wanted.set(false)
        held.releasePage.complete(Unit)
        held.awaitBoth()
        assertFalse(held.jump.result())
        assertEquals("the window must not move after the reader took over", 1, subscription.returnToLatestCallCount)
        assertTrue(conversation.hasMoreAfterTimeline)
    }

    /**
     * The page in flight brings the window to the newest edge after the reader took over: the walk has nothing left to
     * page, and its closing return to the latest still leaves the window where the reader is.
     */
    @Test
    fun aPageReachingTheNewestEdgeAfterATakeoverLeavesTheWindowAlone() {
        val (conversation, subscription) = parkedConversation()
        val wanted = AtomicBoolean(true)
        val parked = checkNotNull(subscription.installedWindow)
        val held =
            holdPageBehindJump(conversation, subscription, wanted::get) {
                subscription.installedWindow = parked.copy(page = parked.page.copy(hasMoreAfter = false))
            }
        wanted.set(false)
        held.releasePage.complete(Unit)
        held.awaitBoth()
        assertFalse(conversation.hasMoreAfterTimeline)
        assertEquals("the window must not move after the reader took over", 1, subscription.returnToLatestCallCount)
        assertFalse(conversation.window.followsLatest)
    }

    /**
     * A return still waiting for the window guard when the reader takes over never moves the window once it gets the
     * guard, and the walk pages nothing either.
     */
    @Test
    fun aReturnWaitingForTheGuardDuringATakeoverLeavesTheWindowAlone() {
        val (conversation, subscription) = parkedConversation()
        subscription.latestReplies += latest(checkNotNull(subscription.installedWindow))
        val wanted = AtomicBoolean(true)
        val guard = conversation.timelineSubscriptionActiveCallMutex
        runBlocking { guard.lock() }
        val jump = scope.async(start = UNDISPATCHED) { conversation.loadToNewestEdge(stillWanted = wanted::get) }
        wanted.set(false)
        guard.unlock()
        awaitConversationCondition { jump.isCompleted }
        assertFalse(jump.result())
        assertEquals(listOf(0, 0), listOf(subscription.returnToLatestCallCount, subscription.forwardsCallCount))
        assertTrue(conversation.hasMoreAfterTimeline)
    }

    /**
     * A tap whose reader took over before it would wait for a page in flight ends at once, without waiting for that
     * page to answer (#4918).
     */
    @Test
    fun aTakeoverBeforeTheWaitEndsTheTapWithoutWaitingForThePage() {
        val (conversation, subscription) = parkedConversation()
        subscription.latestReplies += null
        val pageHeld = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        subscription.beforeBackwardsReply = {
            pageHeld.complete(Unit)
            releasePage.await()
        }
        val guard = conversation.timelineSubscriptionActiveCallMutex
        runBlocking { guard.lock() }
        val asks = AtomicInteger()
        // The tap asks for its return and for its page while wanted, then finds the reader taken over at the wait.
        val wanted = { asks.incrementAndGet() <= 2 }
        val jump = scope.async(start = UNDISPATCHED) { conversation.loadToNewestEdge(stillWanted = wanted) }
        val page = scope.launch(Dispatchers.Main, UNDISPATCHED) { conversation.loadOlderTimelinePage() }
        check(conversation.isLoadingPage && guard.isLocked) { "the page must be queued behind the tap" }
        guard.unlock()
        awaitConversationCondition { pageHeld.isCompleted && jump.isCompleted }
        assertFalse(page.isCompleted)
        assertFalse(jump.result())
        assertEquals("return, page, then the ask before the wait", 3, asks.get())
        releasePage.complete(Unit)
        awaitConversationCondition {
            Snapshot.sendApplyNotifications()
            page.isCompleted
        }
    }

    /**
     * A page that is not in flight and makes no progress still ends the tap, so a window the engine cannot move never
     * holds the jump open and the reader can tap again.
     */
    @Test
    fun aJumpWhosePageMakesNoProgressStillEnds() {
        val (conversation, subscription) = parkedConversation()
        assertFalse(offMain { conversation.loadToNewestEdge() })
        assertEquals(1, subscription.forwardsCallCount)
        assertTrue(conversation.hasMoreAfterTimeline)
    }

    /**
     * A page already in flight answers no progress without trying; the walk waits it out and asks the window it left
     * to return to the latest, instead of giving the tap up (#4863).
     */
    @Test
    fun jumpToBottomWaitsOutAPageInFlightThenReturnsToLatest() =
        runTest {
            var hasMoreAfter = true
            var directReturns = 0
            var pageLoads = 0
            var waits = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { hasMoreAfter },
                    loadNewer = {
                        pageLoads += 1
                        false
                    },
                    returnToLatest = {
                        directReturns += 1
                        if (directReturns == 2) hasMoreAfter = false
                        directReturns == 2
                    },
                    awaitPageInFlight = {
                        waits += 1
                        true
                    },
                )

            assertEquals(true, reachedNewest)
            assertEquals(listOf(2, 1, 1), listOf(directReturns, pageLoads, waits))
        }

    /** Pages that keep arriving in flight are waited out only a bounded number of times, so the walk still ends. */
    @Test
    fun jumpToBottomBoundsItsWaitsForPagesInFlight() =
        runTest {
            var pageLoads = 0
            var waits = 0

            val reachedNewest =
                loadConversationTimelineToNewest(
                    hasMoreAfter = { true },
                    loadNewer = {
                        pageLoads += 1
                        false
                    },
                    awaitPageInFlight = {
                        waits += 1
                        true
                    },
                )

            assertEquals(false, reachedNewest)
            assertEquals(listOf(4, 3), listOf(pageLoads, waits))
        }

    /**
     * Queues a tap's walk to the newest edge ahead of an older page on the held window guard, then lets MDK leave the
     * tap's first return unanswered while the page is held in flight. The tap goes on after the wait only while
     * [wanted] holds, and [onPageAnswer] runs as the page answers. Returns once the tap is shown waiting for the page.
     *
     * The tap asks [wanted] first under the guard for its return, then once more before paging newer. Nothing between
     * that second ask and the wait suspends, so the second ask is the checkpoint: a caller that changes [wanted] after
     * this returns changes it for the check that follows the wait.
     */
    private fun holdPageBehindJump(
        conversation: ConversationController,
        subscription: ScriptedConversationTimelineSubscription,
        wanted: () -> Boolean,
        onPageAnswer: () -> Unit = {},
    ): HeldJump {
        subscription.latestReplies += null
        subscription.latestReplies += latest(checkNotNull(subscription.installedWindow))
        val pageHeld = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        subscription.beforeBackwardsReply = {
            pageHeld.complete(Unit)
            releasePage.await()
            onPageAnswer()
        }
        val asks = AtomicInteger()
        val reachedWait = CompletableDeferred<Unit>()
        val checkpointed = {
            wanted().also { if (asks.incrementAndGet() == 2) reachedWait.complete(Unit) }
        }
        val guard = conversation.timelineSubscriptionActiveCallMutex
        runBlocking { guard.lock() }
        // Undispatched, each runs until it waits on the held guard, so the tap's return queues ahead of the page.
        val jump = scope.async(start = UNDISPATCHED) { conversation.loadToNewestEdge(stillWanted = checkpointed) }
        val page = scope.launch(Dispatchers.Main, UNDISPATCHED) { conversation.loadOlderTimelinePage() }
        check(conversation.isLoadingPage && guard.isLocked) { "the page must be queued behind the tap" }
        guard.unlock()
        awaitConversationCondition { pageHeld.isCompleted && reachedWait.isCompleted }
        assertEquals(1, subscription.returnToLatestCallCount)
        settle()
        assertFalse("the tap must wait for the page in flight, not give up", jump.isCompleted)
        return HeldJump(jump, page, releasePage)
    }

    /** A tap waiting on a held page: [releasePage] lets the page answer. */
    private class HeldJump(
        val jump: Deferred<Boolean>,
        val page: Job,
        val releasePage: CompletableDeferred<Unit>,
    ) {
        /** Waits for the page and the tap to finish, sending the page's state writes on as they land. */
        fun awaitBoth() =
            awaitConversationCondition {
                Snapshot.sendApplyNotifications()
                page.isCompleted && jump.isCompleted
            }
    }

    /** Opens a conversation whose installed window is parked in history with rows both before and after it. */
    private fun parkedConversation(): Pair<ConversationController, ScriptedConversationTimelineSubscription> {
        val rows = List(3) { index -> timelineRecord("%064x".format(index + 1), (index + 1).toULong()) }
        val opening = timelinePage(*rows.toTypedArray()).copy(hasMoreBefore = true, hasMoreAfter = true)
        val subscription = ScriptedConversationTimelineSubscription(opening)
        subscription.installedWindow = InstalledConversationWindow(opening, frame(ConversationAnchorKindFfi.RETAINED))
        val subscriptions = ScriptedConversationLiveSubscriptions(listOf(subscription), conversationTimelineTestGroup())
        val conversation =
            ConversationController(
                appState = conversationTimelineTestAppState(subscriptions.subscriptions),
                initialGroup = conversationTimelineTestGroup(),
                initialMemberSnapshot = conversationTimelineMemberSnapshot(),
                groupRosterReader = { _, _ -> conversationTimelineGroupRoster() },
                startOnConstruction = true,
            )
        controller = conversation
        awaitConversationCondition {
            conversation.window.readySubscription === subscription && conversation.hasMoreAfterTimeline
        }
        return conversation to subscription
    }

    /** Runs [block] off the main thread while the main looper keeps turning, and returns its result. */
    private fun offMain(block: suspend () -> Boolean): Boolean {
        val reply = scope.async { block() }
        awaitConversationCondition { reply.isCompleted }
        return reply.result()
    }

    /** Turns the main looper for a settled stretch, so work that could still run has run. */
    private fun settle() {
        var polls = 0
        awaitConversationCondition {
            Snapshot.sendApplyNotifications()
            ++polls >= SETTLED_POLLS
        }
    }

    private fun Deferred<Boolean>.result(): Boolean = runBlocking { await() }

    private companion object {
        const val SETTLED_POLLS = 30

        /** The latest window MDK installs for [parked]'s rows once it returns: nothing after it. */
        fun latest(parked: InstalledConversationWindow) =
            InstalledConversationWindow(
                parked.page.copy(hasMoreAfter = false),
                frame(ConversationAnchorKindFfi.LATEST, sequence = 2uL),
            )

        /** A window sidecar at revision [sequence] whose MDK anchor outcome is [kind]. */
        fun frame(
            kind: ConversationAnchorKindFfi,
            sequence: ULong = 1uL,
        ) = MarmotWindowTestFakes.conversationFrame("Window").copy(
            revision = ConversationWindowRevisionFfi("test", sequence),
            anchor = ConversationAnchorOutcomeFfi(kind, 1u),
        )
    }
}
