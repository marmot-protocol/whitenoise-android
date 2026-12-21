package dev.ipf.whitenoise.android.ui.conversation

import android.os.Looper
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.ConversationAnchorKindFfi
import dev.ipf.marmotkit.ConversationAnchorOutcomeFfi
import dev.ipf.marmotkit.ConversationWindowRevisionFfi
import dev.ipf.whitenoise.android.core.ConversationSearchMatch
import dev.ipf.whitenoise.android.state.CONVERSATION_PAGE_NOT_READY_ATTEMPTS
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationPageLoad
import dev.ipf.whitenoise.android.state.ConversationPagingOrigin
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.InstalledConversationWindow
import dev.ipf.whitenoise.android.state.MarmotWindowTestFakes
import dev.ipf.whitenoise.android.state.MessageAvailability
import dev.ipf.whitenoise.android.state.ScriptedConversationLiveSubscriptions
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.conversationTimelineGroupRoster
import dev.ipf.whitenoise.android.state.conversationTimelineMemberSnapshot
import dev.ipf.whitenoise.android.state.conversationTimelineTestAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.state.ensureWindowFollowsLatest
import dev.ipf.whitenoise.android.state.isLoadingPage
import dev.ipf.whitenoise.android.state.loadMessageAvailability
import dev.ipf.whitenoise.android.state.loadNewerPageInternal
import dev.ipf.whitenoise.android.state.loadSearchResultMessageAvailable
import dev.ipf.whitenoise.android.state.returnToLatestWindow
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Jump to newest against a history page already in flight (#4863). */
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

    /** An unanswered return waits for the older page in flight, then returns to the latest and reaches the edge. */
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

    /** A reader taking over during the page wait keeps the window where it is. */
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

    /** A page reaching the edge after a takeover leaves the window where the reader is. */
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

    /** A return waiting on the window guard during a takeover never moves the window or pages. */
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

    /** An idle page that makes no progress ends the tap so the reader can tap again. */
    @Test
    fun aJumpWhosePageMakesNoProgressStillEnds() {
        val (conversation, subscription) = parkedConversation()
        assertFalse(offMain { conversation.loadToNewestEdge() })
        assertEquals(1, subscription.forwardsCallCount)
        assertTrue(conversation.hasMoreAfterTimeline)
    }

    /** Transient stale and not-ready answers retry returnToLatest directly instead of paging forward (#5763). */
    @Test
    fun aTransientStaleOrNotReadyReturnRetriesDirectlyWithoutForwardPaging() {
        val (conversation, subscription) = parkedConversation()
        val parked = checkNotNull(subscription.installedWindow)
        val latestWindow = latest(parked)
        subscription.latestOutcomes +=
            TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.SUPERSEDED, parked.page)
        subscription.latestOutcomes +=
            TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, parked.page)
        subscription.latestOutcomes += TimelinePageOutcome.Advanced(latestWindow.page)
        subscription.latestReplies += latestWindow

        assertTrue(offMain { conversation.loadToNewestEdge() })
        assertEquals(3, subscription.returnToLatestCallCount)
        assertEquals("direct return retries must avoid sequential forward paging", 0, subscription.forwardsCallCount)
        assertFalse(conversation.hasMoreAfterTimeline)
        assertTrue(conversation.window.followsLatest)
    }

    /** A retryable return stops retrying as soon as the reader takes over. */
    @Test
    fun aRetryableReturnStopsRetryingWhenTheReaderTakesOver() {
        val (conversation, subscription) = parkedConversation()
        val parked = checkNotNull(subscription.installedWindow)
        val latestWindow = latest(parked)
        val wanted = AtomicBoolean(true)
        subscription.latestOutcomes +=
            TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.SUPERSEDED, parked.page)
        subscription.latestOutcomes += TimelinePageOutcome.Advanced(latestWindow.page)
        subscription.latestReplies += latestWindow
        subscription.beforeLatestReply = { wanted.set(false) }

        assertFalse(offMain { conversation.loadToNewestEdge(stillWanted = wanted::get) })
        assertEquals(1, subscription.returnToLatestCallCount)
        assertEquals(0, subscription.forwardsCallCount)
        assertTrue(conversation.hasMoreAfterTimeline)
    }

    /** An in-flight page is waited out and the window asked to return, instead of giving the tap up (#4863). */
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

    /** Indexed in-chat search uses one exact native window jump before falling back to paging (#5784). */
    @Test
    fun searchResultUsesExactWindowJumpWhenSupported() {
        val matchId = "ee".repeat(32)
        val matchPage = timelinePage(timelineRecord(matchId, 500uL))
        val (conversation, subscription) =
            parkedConversation(
                jumpOutcomes =
                    mutableListOf(
                        ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(matchPage)),
                    ),
            )
        subscription.beforeJumpReply = {
            subscription.installedWindow =
                InstalledConversationWindow(matchPage, frame(ConversationAnchorKindFfi.RETAINED, sequence = 2uL))
        }

        val reached =
            scope
                .async(Dispatchers.Main) {
                    conversation.loadSearchResultMessageAvailable(ConversationSearchMatch(matchId, 500uL))
                }.also { awaitConversationCondition { it.isCompleted } }
                .result()

        assertTrue(reached)
        assertEquals(1, subscription.jumpCallCount)
        assertEquals(0, subscription.backwardsCallCount)
        assertEquals(0, subscription.forwardsCallCount)
        assertEquals(listOf(matchId), conversation.timeline.map { it.record.messageIdHex })
    }

    /** An exact jump reporting MISSING ends search traversal immediately instead of walking history (#5784). */
    @Test
    fun searchResultStopsImmediatelyWhenExactJumpReportsMissing() {
        val missingId = "ef".repeat(32)
        val (conversation, subscription) =
            parkedConversation(jumpOutcomes = mutableListOf(ConversationJumpOutcome.Missing))

        val reached =
            offMain { conversation.loadSearchResultMessageAvailable(ConversationSearchMatch(missingId, 500uL)) }

        assertFalse(reached)
        assertEquals(1, subscription.jumpCallCount)
        assertEquals(0, subscription.backwardsCallCount)
        assertEquals(0, subscription.forwardsCallCount)
    }

    /** Cancelling a search jump while awaiting the active-call guard issues no jump or fallback page (#5784). */
    @Test
    fun searchResultCancelledWhileWaitingOnActiveCallMutexIssuesNoJumpOrPage() {
        val matchId = "ed".repeat(32)
        val matchPage = timelinePage(timelineRecord(matchId, 500uL))
        val (conversation, subscription) =
            parkedConversation(
                jumpOutcomes =
                    mutableListOf(
                        ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(matchPage)),
                    ),
            )
        val current = AtomicBoolean(true)
        val guard = conversation.timelineSubscriptionActiveCallMutex
        runBlocking { guard.lock() }
        val search =
            scope.async(Dispatchers.Main, start = UNDISPATCHED) {
                conversation.loadSearchResultMessageAvailable(
                    ConversationSearchMatch(matchId, 500uL),
                    isCurrent = current::get,
                )
            }
        current.set(false)
        guard.unlock()
        awaitConversationCondition { search.isCompleted }
        assertFalse(search.result())
        assertEquals(0, subscription.jumpCallCount)
        assertEquals(0, subscription.backwardsCallCount)
        assertEquals(0, subscription.forwardsCallCount)
    }

    /** Refreshing a MESSAGE-anchored window to RETAINED on the same rows during backoff preserves the retry (#5784). */
    @Test
    fun newerPageNotReadyBackoffContinuesWhenSameParkedPositionRefreshes() {
        val newerId = "f1".repeat(32)
        val forwards = mutableListOf<TimelinePageOutcome>()
        val (conversation, subscription) = parkedConversation(forwardsOutcomes = forwards)
        val messageAnchored =
            checkNotNull(subscription.installedWindow).copy(
                frame = frame(ConversationAnchorKindFfi.MESSAGE, sequence = 1uL),
            )
        subscription.installedWindow = messageAnchored
        val refreshed = messageAnchored.copy(frame = frame(ConversationAnchorKindFfi.RETAINED, sequence = 2uL))
        val advancedPage =
            timelinePage(*(messageAnchored.page.messages + timelineRecord(newerId, 10uL)).toTypedArray())
                .copy(hasMoreBefore = true, hasMoreAfter = false)
        forwards += TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, messageAnchored.page)
        forwards += TimelinePageOutcome.Advanced(advancedPage)

        val paging =
            scope.async(Dispatchers.Main) {
                conversation.loadNewerPageInternal(ConversationPagingOrigin.EXPLICIT, warmEventCards = false)
            }
        awaitConversationCondition { subscription.forwardsCallCount >= 1 }
        // Passive visible-read anchor parks the same MESSAGE-anchored rows as RETAINED during backoff.
        subscription.installedWindow = refreshed
        awaitConversationCondition {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            paging.isCompleted
        }
        assertNotEquals(ConversationPageLoad.INACTIVE, runBlocking { paging.await() })
        assertEquals(2, subscription.forwardsCallCount)
    }

    /** Forward-paging NOT_READY backoff unlocks the guard and stops once returnToLatest supersedes it (#5784). */
    @Test
    fun newerPageNotReadyBackoffDoesNotBlockReturnToLatest() {
        val forwards = mutableListOf<TimelinePageOutcome>()
        val (conversation, subscription) = parkedConversation(forwardsOutcomes = forwards)
        val parked = checkNotNull(subscription.installedWindow)
        repeat(CONVERSATION_PAGE_NOT_READY_ATTEMPTS) {
            forwards += TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, parked.page)
        }
        subscription.latestReplies += latest(parked)

        val paging =
            scope.async {
                conversation.loadNewerPageInternal(ConversationPagingOrigin.AUTOMATIC)
            }
        try {
            awaitConversationCondition { subscription.forwardsCallCount >= 1 }
            assertTrue(offMain { conversation.returnToLatestWindow(warmEventCards = false) })
            assertEquals(1, subscription.returnToLatestCallCount)
            assertTrue(conversation.window.followsLatest)
        } finally {
            awaitConversationCondition { paging.isCompleted }
        }
        assertEquals(ConversationPageLoad.INACTIVE, runBlocking { paging.await() })
        assertEquals(
            "stale forward retry must not page after returnToLatest replaced the window",
            1,
            subscription.forwardsCallCount,
        )
    }

    /** A history jump during forward NOT_READY backoff stops the stale forward retry from paging it (#5784). */
    @Test
    fun newerPageNotReadyBackoffStopsWhenHistoryJumpReplacesWindow() {
        val targetId = "f0".repeat(32)
        val targetPage = timelinePage(timelineRecord(targetId, 1uL)).copy(hasMoreAfter = true)
        val forwards = mutableListOf<TimelinePageOutcome>()
        val jumpOutcomes =
            mutableListOf<ConversationJumpOutcome>(
                ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(targetPage)),
            )
        val (conversation, subscription) =
            parkedConversation(forwardsOutcomes = forwards, jumpOutcomes = jumpOutcomes)
        val parked = checkNotNull(subscription.installedWindow)
        repeat(CONVERSATION_PAGE_NOT_READY_ATTEMPTS) {
            forwards += TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, parked.page)
        }
        subscription.beforeJumpReply = {
            subscription.installedWindow =
                InstalledConversationWindow(targetPage, frame(ConversationAnchorKindFfi.RETAINED, sequence = 2uL))
        }

        val paging =
            scope.async {
                conversation.loadNewerPageInternal(ConversationPagingOrigin.AUTOMATIC)
            }
        try {
            awaitConversationCondition { subscription.forwardsCallCount >= 1 }
            val availability =
                scope.async(Dispatchers.Main) { conversation.loadMessageAvailability(targetId) }.also {
                    awaitConversationCondition { it.isCompleted }
                }
            assertEquals(MessageAvailability.AVAILABLE, runBlocking { availability.await() })
            assertEquals(listOf(targetId), conversation.timeline.map { it.record.messageIdHex })
        } finally {
            awaitConversationCondition { paging.isCompleted }
        }
        assertEquals(ConversationPageLoad.INACTIVE, runBlocking { paging.await() })
        assertEquals(
            "stale forward retry must not page the jumped-to history window",
            1,
            subscription.forwardsCallCount,
        )
        assertEquals(listOf(targetId), conversation.timeline.map { it.record.messageIdHex })
    }

    /** Send reveal and explicit target jumps pause automatic paging while passive tail updates do not (#5784). */
    @Test
    fun explicitJumpReasonsPauseAutomaticPagingWhilePassiveCorrectionsDoNot() {
        val pausedReasons =
            listOf(
                ConversationScrollReason.JumpToNewest,
                ConversationScrollReason.Send,
                ConversationScrollReason.Mention,
                ConversationScrollReason.Reply,
                ConversationScrollReason.Search,
                ConversationScrollReason.FocusMessage,
            )
        pausedReasons.forEach { reason ->
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val coordinator = ConversationScrollCoordinator(LazyListConversationScrollWriter(LazyListState()))
            val job =
                scope.launch {
                    coordinator.programmaticJump(targetMessageId = null, reason = reason) {
                        started.complete(Unit)
                        release.await()
                    }
                }
            awaitConversationCondition { started.isCompleted }
            assertTrue("$reason must pause automatic paging", coordinator.pausesAutomaticPaging)
            release.complete(Unit)
            awaitConversationCondition { job.isCompleted }
            assertFalse("$reason must release pause once done", coordinator.pausesAutomaticPaging)
        }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val coordinator = ConversationScrollCoordinator(LazyListConversationScrollWriter(LazyListState()))
        val passive =
            scope.launch {
                coordinator.programmaticJump(targetMessageId = null, reason = ConversationScrollReason.NewMessage) {
                    started.complete(Unit)
                    release.await()
                }
            }
        awaitConversationCondition { started.isCompleted }
        assertFalse("passive tail follow must not pause automatic paging", coordinator.pausesAutomaticPaging)
        release.complete(Unit)
        awaitConversationCondition { passive.isCompleted }
    }

    /** Send reveal detects a parked native window even before an unlocked park finishes committing (#5784). */
    @Test
    fun ensureWindowFollowsLatestReturnsParkedNativeWindowBeforeParkCommits() {
        val (conversation, subscription) = parkedConversation()
        val latestWindow = latest(checkNotNull(subscription.installedWindow))
        subscription.latestReplies += latestWindow
        assertTrue(offMain { conversation.returnToLatestWindow(warmEventCards = false) })
        assertTrue(conversation.window.followsLatest)

        // Simulate a native park whose setVisibleAnchor updated the handle before its card warm committed on main.
        subscription.installedWindow =
            latestWindow.copy(frame = frame(ConversationAnchorKindFfi.RETAINED, sequence = 3uL))
        subscription.latestReplies +=
            latestWindow.copy(frame = frame(ConversationAnchorKindFfi.LATEST, sequence = 4uL))

        assertTrue(offMain { conversation.ensureWindowFollowsLatest(warmEventCards = false) })
        assertEquals(2, subscription.returnToLatestCallCount)
        assertTrue(conversation.window.followsLatest)
    }

    /** Explicit navigation leases pause automatic paging in both directions and release cleanly (#5784). */
    @Test
    fun explicitNavigationLeasePausesAutomaticPagingAndReleasesOnCompletion() {
        val (conversation, _) = parkedConversation()
        assertFalse(conversation.automaticPaging.pausedForExplicitNavigation)
        runBlocking {
            conversation.automaticPaging.whileExplicitNavigationRuns {
                assertTrue(conversation.automaticPaging.pausedForExplicitNavigation)
                conversation.automaticPaging.whileExplicitNavigationRuns {
                    assertTrue(conversation.automaticPaging.pausedForExplicitNavigation)
                }
                assertTrue(conversation.automaticPaging.pausedForExplicitNavigation)
            }
        }
        assertFalse(conversation.automaticPaging.pausedForExplicitNavigation)
    }

    /** Holds an older page in flight behind an unanswered tap return; [wanted] is checked before paging newer. */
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
    private fun parkedConversation(
        forwardsOutcomes: MutableList<TimelinePageOutcome> = mutableListOf(),
        jumpOutcomes: MutableList<ConversationJumpOutcome> = mutableListOf(),
    ): Pair<ConversationController, ScriptedConversationTimelineSubscription> {
        val rows = List(3) { index -> timelineRecord("%064x".format(index + 1), (index + 1).toULong()) }
        val opening = timelinePage(*rows.toTypedArray()).copy(hasMoreBefore = true, hasMoreAfter = true)
        val subscription =
            ScriptedConversationTimelineSubscription(
                opening,
                forwardsOutcomes = forwardsOutcomes,
                jumpOutcomes = jumpOutcomes,
            )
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
