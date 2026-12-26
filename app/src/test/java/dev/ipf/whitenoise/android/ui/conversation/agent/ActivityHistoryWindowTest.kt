package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AgentTimelinePresentation
import dev.ipf.whitenoise.android.state.ConversationJumpOutcome
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.ConversationWindowUnchangedReason
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityHistoryWindowTest {
    /** Lifecycle collection runs on Main, so Main shares the test scheduler that runTest adopts. */
    @Before
    fun useTestMain() {
        Dispatchers.setMain(StandardTestDispatcher())
    }

    /** Restores Main after runTest has finished every child coroutine. */
    @After
    fun resetTestMain() {
        Dispatchers.resetMain()
    }

    /**
     * The window pages both ways, follows live updates and cancels then closes its handle when collection is
     * cancelled, keeping the last page for the next collection.
     */
    @Test
    fun independentWindowPagesReceivesLiveUpdatesAndCloses() =
        runTest {
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription()
            val collect = launch { history.collect { subscription } }
            runCurrent()

            assertEquals(subscription.latest, history.page)
            assertTrue(history.move(older = true))
            assertEquals(subscription.older, history.page)
            assertTrue(history.move(older = false))
            assertEquals(subscription.latest, history.page)

            val replaced = subscription.latest.copy(hasMoreBefore = false)
            subscription.updates.send(replaced)
            runCurrent()
            assertEquals(replaced, history.page)

            collect.cancelAndJoin()
            assertEquals(listOf("cancel", "close"), subscription.teardown)
            assertEquals(replaced, history.page)
        }

    /**
     * Stopping the lifecycle closes the stream and keeps the page, and starting it again opens exactly one new stream
     * while the old page stays on screen until the new one replaces it.
     */
    @Test
    fun stopClosesTheStreamAndStartOpensOneWithoutALoadingState() =
        runTest {
            val owner = StartedLifecycleOwner()
            val history = ActivityHistoryWindow()
            val first = TestActivitySubscription(TimelinePageFfi(emptyList(), true, false))
            val second = TestActivitySubscription(TimelinePageFfi(emptyList(), false, false))
            val reopening = CompletableDeferred<ConversationTimelineSubscriptionHandle>()
            val opens = mutableListOf<String>()
            val collect =
                launch {
                    history.collectWhileStarted(owner.lifecycle) {
                        opens += "open"
                        if (opens.size == 1) first else reopening.await()
                    }
                }
            runCurrent()
            assertEquals(first.latest, history.page)

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            runUntil { first.teardown.size == 2 }
            assertEquals(listOf("cancel", "close"), first.teardown)
            assertEquals(first.latest, history.page)
            assertFalse(history.move(older = true))

            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runUntil { opens.size == 2 }
            assertEquals(listOf("open", "open"), opens)
            assertEquals(first.latest, history.page)
            reopening.complete(second)
            runCurrent()
            assertEquals(second.latest, history.page)
            assertTrue(second.teardown.isEmpty())
            assertFalse(history.disconnected)
            collect.cancelAndJoin()
        }

    /**
     * Returning after a stop on an older page recenters the new stream on that page's middle row instead of jumping to
     * the newest page, and falls back to the newest page when that row is gone.
     */
    @Test
    fun restartOnAnOlderPageRecentersOnItsMiddleRow() =
        runTest {
            val records =
                AgentRecordingFixtures
                    .load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
                    .mapNotNull { it.projected }
            val olderPage = TimelinePageFfi(records.take(3), true, true)
            val middle = records[1].messageIdHex
            val recentered = olderPage.copy(hasMoreBefore = false)
            val owner = StartedLifecycleOwner()
            val history = ActivityHistoryWindow()
            val first = TestActivitySubscription(older = olderPage)
            val second = TestActivitySubscription(jumpPages = mapOf(middle to recentered))
            val third = TestActivitySubscription(TimelinePageFfi(records.takeLast(1), true, false))
            val handles = ArrayDeque(listOf(first, second, third))
            val collect = launch { history.collectWhileStarted(owner.lifecycle) { handles.removeFirst() } }
            runCurrent()
            assertTrue(history.move(older = true))
            assertEquals(olderPage, history.page)

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            runUntil { first.teardown.size == 2 }
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runUntil { second.jumps.isNotEmpty() }
            assertEquals(listOf(middle), second.jumps)
            assertEquals(recentered, history.page)

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            runUntil { second.teardown.size == 2 }
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runUntil { third.jumps.isNotEmpty() }
            assertEquals(listOf(middle), third.jumps)
            assertEquals(third.latest, history.page)
            collect.cancelAndJoin()
        }

    /**
     * A return whose jump MDK answers NOT_READY keeps the older page on screen while the jump is retried, then lands on
     * the recentered page instead of the newest one. When MDK stays busy through every retry, the older page still
     * stays until MDK's own retry of the pending jump delivers the recentered page through the stream.
     */
    @Test
    fun restartRetriesANotReadyJumpOnTheKeptPage() =
        runTest {
            returnToOlderPage(notReadyJumps = 1) { history, handle, older, recentered ->
                assertEquals(older, history.page)
                advanceUntilIdle()
                assertEquals(2, handle.jumps.size)
                assertEquals(recentered, history.page)
            }
            returnToOlderPage(notReadyJumps = 4) { history, handle, older, recentered ->
                advanceUntilIdle()
                assertEquals(4, handle.jumps.size)
                assertEquals(older, history.page)
                handle.updates.send(recentered)
                runCurrent()
                assertEquals(recentered, history.page)
            }
        }

    /** A Newer page chosen while a return's jump waits out NOT_READY stays instead of being recentered over. */
    @Test
    fun pageChosenDuringARetriedReturnJumpStays() =
        runTest {
            returnToOlderPage(notReadyJumps = 1) { history, handle, _, _ ->
                assertTrue(history.move(older = false))
                assertEquals(handle.latest, history.page)
                advanceUntilIdle()
                assertEquals(1, handle.jumps.size)
                assertEquals(handle.latest, history.page)
            }
        }

    /**
     * Leaves the sheet on an older page, stops it and starts it again on a stream whose jump to that page's middle row
     * MDK answers NOT_READY [notReadyJumps] times, then runs [check] with the window, the new stream, the older page
     * and the recentered page while the first jump is waiting to retry.
     */
    private suspend fun TestScope.returnToOlderPage(
        notReadyJumps: Int,
        check: suspend (ActivityHistoryWindow, TestActivitySubscription, TimelinePageFfi, TimelinePageFfi) -> Unit,
    ) {
        val records =
            AgentRecordingFixtures
                .load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
                .mapNotNull { it.projected }
        val olderPage = TimelinePageFfi(records.take(3), true, true)
        val middle = records[1].messageIdHex
        val recentered = olderPage.copy(hasMoreBefore = false)
        val owner = StartedLifecycleOwner()
        val history = ActivityHistoryWindow()
        val first = TestActivitySubscription(older = olderPage)
        val second =
            TestActivitySubscription(
                TimelinePageFfi(records.takeLast(1), true, false),
                jumpPages = mapOf(middle to recentered),
                notReadyJumps = notReadyJumps,
            )
        val handles = ArrayDeque(listOf(first, second))
        val collect = launch { history.collectWhileStarted(owner.lifecycle) { handles.removeFirst() } }
        runCurrent()
        assertTrue(history.move(older = true))
        owner.lifecycle.currentState = Lifecycle.State.CREATED
        runUntil { first.teardown.size == 2 }
        owner.lifecycle.currentState = Lifecycle.State.STARTED
        runUntil { second.jumps.isNotEmpty() }
        assertEquals(listOf(middle), second.jumps)
        check(history, second, olderPage, recentered)
        collect.cancelAndJoin()
    }

    /** An Older request that a lifecycle stop interrupts is not reported as a failed page. */
    @Test
    fun stopDuringAPageRequestIsNotAPageFailure() =
        runTest {
            val owner = StartedLifecycleOwner()
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription()
            val interrupted = CompletableDeferred<TimelinePageOutcome>()
            subscription.olderOutcome = interrupted
            val collect = launch { history.collectWhileStarted(owner.lifecycle) { subscription } }
            runCurrent()
            val move = async { history.move(older = true) }
            runCurrent()

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            runUntil { subscription.teardown.size == 2 }
            interrupted.complete(TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.TERMINAL, null))
            runCurrent()
            assertTrue(move.await())
            assertEquals(subscription.latest, history.page)
            collect.cancelAndJoin()
        }

    /** A stream that ends clears the page and stays disconnected across a restart until the person retries. */
    @Test
    fun endedStreamStaysDisconnectedAcrossARestart() =
        runTest {
            val owner = StartedLifecycleOwner()
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription()
            var opens = 0
            val collect =
                launch {
                    history.collectWhileStarted(owner.lifecycle) {
                        opens++
                        subscription
                    }
                }
            runCurrent()
            subscription.updates.close()
            runUntil { history.disconnected }
            assertEquals(listOf("cancel", "close"), subscription.teardown)
            assertNull(history.page)

            owner.lifecycle.currentState = Lifecycle.State.CREATED
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            runCurrent()
            assertEquals(1, opens)
            collect.cancelAndJoin()
        }

    /** Cancelling while the subscription is still opening closes the handle without reading a snapshot. */
    @Test
    fun cancellationDuringOpenClosesTheHandleWithoutReadingIt() =
        runTest {
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription()
            val pendingOpen = CompletableDeferred<ConversationTimelineSubscriptionHandle>()
            val collect = launch { history.collect { pendingOpen.await() } }
            runCurrent()

            collect.cancel()
            pendingOpen.complete(subscription)
            collect.join()

            assertEquals(0, subscription.snapshotReads)
            assertEquals(listOf("cancel", "close"), subscription.teardown)
            assertNull(history.page)
        }

    /** A live revision that stops the running turn replaces it in place in the open history. */
    @Test
    fun openHistoryReplacesTheRunningTurnWithItsStoppedRevision() =
        runTest {
            val turn =
                AgentRecordingFixtures
                    .load("codex_approval_allowed", events = 6)
                    .mapNotNull { it.projected }
                    .single { it.agentItem?.itemType == "turn" }
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription(TimelinePageFfi(listOf(turn), false, false))
            val collect = launch { history.collect { subscription } }
            runCurrent()
            assertTrue(history.onlyItem().state.isOpen)

            val running = requireNotNull(turn.agentItem)
            val revision = running.copy(state = AgentItemStateFfi.CANCELLED, version = running.version + 1uL)
            val stopped = turn.copy(agentItem = revision)
            subscription.updates.send(TimelinePageFfi(listOf(stopped), false, false))
            runCurrent()

            val replacement = history.onlyItem()
            assertEquals(turn.messageIdHex, replacement.rowId)
            assertEquals(AgentItemState.Cancelled, replacement.state)
            collect.cancelAndJoin()
        }

    /** Ordinary replacements keep the overview inputs stable, including items outside the chat window. */
    @Test
    fun ordinaryArrivalRetainsActivityOverviewInputs() =
        runTest {
            val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
            val records = rows.mapNotNull { it.projected }
            val ordinary = records.first { it.agentItem == null }
            val arrival = ordinary.copy(messageIdHex = "ordinary-replacement", tags = emptyList())
            val loaded = rows.first { it.projected?.agentItem != null }
            val presentation = AgentTimelinePresentation { listOf(loaded) }
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription(TimelinePageFfi(records, false, false))
            val collect = launch { history.collect { subscription } }
            runCurrent()
            val before = requireNotNull(history.overviewInputs())
            val items = agentOverviewItems(before, emptySet(), readItem = presentation::itemFor)
            val loadedId = loaded.record.messageIdHex
            assertSame(presentation.rows.single().item, items.single { it.rowId == loadedId })
            assertTrue(items.any { it.rowId != loadedId })
            val emissions = mutableListOf<List<AgentItemReader.Input>?>()
            val observe =
                launch {
                    history.observeOverviewInputs { emptySet() }.collect { (inputs, _) -> emissions += inputs }
                }
            runCurrent()

            val replacement =
                records.map { row ->
                    val tokens = requireNotNull(row.contentTokens)
                    row.copy(contentTokens = tokens.copy(blankLinesBefore = tokens.blankLinesBefore.copyOf()))
                }
            val originalTokens = records.first().contentTokens?.blankLinesBefore
            val replacementTokens = replacement.first().contentTokens?.blankLinesBefore
            assertNotSame(originalTokens, replacementTokens)
            subscription.updates.send(subscription.latest.copy(messages = replacement + arrival))
            runCurrent()
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertEquals(arrival, history.page?.messages?.last())
            assertEquals(before, history.overviewInputs())
            assertEquals(listOf(before), emissions)
            observe.cancelAndJoin()
            collect.cancelAndJoin()
        }

    /** While the transcript is scrolled back, only a changed latest-page input needs a new decode. */
    @Test
    fun revisedOverviewDecodesOnlyTheChangedOutOfWindowItem() =
        runTest {
            val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
            val records = rows.mapNotNull { it.projected }
            val turn = records.single { it.agentItem?.itemType == "turn" }
            val running = requireNotNull(turn.agentItem)
            val done = running.copy(state = AgentItemStateFfi.DONE, version = running.version + 1uL)
            val revised = turn.copy(agentItem = done)
            val olderTranscript = AgentTimelinePresentation { rows.filter { it.projected?.agentItem == null } }
            val reads = mutableListOf<String>()
            val items =
                AgentOverviewPageItems { input ->
                    reads += input.rowId
                    olderTranscript.itemFor(input)
                }
            val history = ActivityHistoryWindow()
            val subscription = TestActivitySubscription(TimelinePageFfi(records, false, false))
            val collect = launch { history.collect { subscription } }
            runCurrent()
            val first = items.items(requireNotNull(history.overviewInputs()), emptySet())
            assertTrue(first.size > 2)

            reads.clear()
            val replacement = records.map { if (it == turn) revised else it }
            subscription.updates.send(subscription.latest.copy(messages = replacement))
            runCurrent()
            val updated = items.items(requireNotNull(history.overviewInputs()), emptySet())
            assertEquals(listOf(turn.messageIdHex), reads)
            assertEquals(AgentItemState.Done, updated.single { it.rowId == turn.messageIdHex }.state)
            first.filterNot { it.rowId == turn.messageIdHex }.forEach { old ->
                assertSame(old, updated.single { it.rowId == old.rowId })
            }

            val (deleted, evicted) = first.filterNot { it.rowId == turn.messageIdHex }.map { it.rowId }
            val reducedPage = replacement.filterNot { it.messageIdHex == evicted }
            subscription.updates.send(subscription.latest.copy(messages = reducedPage))
            runCurrent()
            reads.clear()
            val reduced = items.items(requireNotNull(history.overviewInputs()), setOf(deleted))
            assertTrue(reduced.none { it.rowId == deleted || it.rowId == evicted })
            assertTrue(reads.isEmpty())
            subscription.updates.send(subscription.latest.copy(messages = replacement))
            runCurrent()
            items.items(requireNotNull(history.overviewInputs()), emptySet())
            assertEquals(setOf(deleted, evicted), reads.toSet())
            collect.cancelAndJoin()
        }

    /** An ordinary update drops a locally expired approval before the runtime removes it from the page. */
    @Test
    fun ordinaryArrivalDropsExpiredOverviewApproval() =
        runTest {
            val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
            val records = rows.mapNotNull { it.projected }
            val approval = records.single { it.agentItem?.itemType == "approval" }
            val expiry = approval.timelineAt + 1uL
            val expiring = approval.copy(retentionExpiresAt = expiry)
            val arrival = records.first { it.agentItem == null }
            var now = expiry.toLong() * 1_000L - 1L
            val history = ActivityHistoryWindow { now }
            val subscription = TestActivitySubscription(TimelinePageFfi(listOf(expiring), false, false))
            val collect = launch { history.collect { subscription } }
            runCurrent()
            assertEquals(listOf(expiring.messageIdHex), history.overviewInputs()?.map { it.rowId })

            now++
            subscription.updates.send(subscription.latest.copy(messages = listOf(expiring, arrival)))
            runCurrent()
            assertEquals(listOf(expiring, arrival), history.page?.messages)
            assertTrue(history.overviewInputs()?.isEmpty() == true)
            assertTrue(expiring in history.settlementRows)
            collect.cancelAndJoin()
        }

    /** A local deletion refresh excludes approvals that expired while the Activity page stayed unchanged. */
    @Test
    fun deletionRefreshDropsExpiredOverviewApproval() =
        runTest {
            val rows = AgentRecordingFixtures.load("codex_approval_allowed", events = 6, prompt = "Run greet.py")
            val records = rows.mapNotNull { it.projected }
            val approval = records.single { it.agentItem?.itemType == "approval" }
            val turn = records.single { it.agentItem?.itemType == "turn" }
            val expiresAt = approval.timelineAt + 1uL
            val expiring = approval.copy(retentionExpiresAt = expiresAt)
            var now = expiresAt.toLong() * 1_000L - 1L
            val history = ActivityHistoryWindow { now }
            val page = TimelinePageFfi(listOf(turn, expiring), false, false)
            val collect = launch { history.collect { TestActivitySubscription(page) } }
            runCurrent()

            val overlay = mutableStateOf(emptySet<String>())
            val pageItems = AgentOverviewPageItems(AgentItemReader::read)
            val updates = mutableListOf<List<String>>()
            val observe =
                launch {
                    history.observeOverviewInputs { overlay.value }.collect { (inputs, deleted) ->
                        updates += pageItems.items(requireNotNull(inputs), deleted).map { it.rowId }
                    }
                }
            runCurrent()
            val initial = listOf(turn.messageIdHex, approval.messageIdHex)
            assertEquals(listOf(initial), updates)

            now++
            runCurrent()
            assertEquals(listOf(initial), updates)
            overlay.value = setOf(turn.messageIdHex)
            Snapshot.sendApplyNotifications()
            runCurrent()
            assertSame(page, history.page)
            assertEquals(listOf(initial, emptyList<String>()), updates)

            observe.cancelAndJoin()
            collect.cancelAndJoin()
        }

    /** Reads the single agent item on the window's current page. */
    private fun ActivityHistoryWindow.onlyItem() =
        activityHistoryRows(requireNotNull(page), emptySet()).single().let { row ->
            requireNotNull(AgentItemReader.read(row.record, row.projected))
        }

    /**
     * Runs queued test work until [condition] holds, waiting for teardown that finishes on the IO dispatcher. A restart
     * opens its stream only after the stopped collection has returned from that teardown, which is later than the
     * handle's recorded close, so a test waits here for the restarted stream too.
     */
    private fun TestScope.runUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        runCurrent()
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not met in time" }
            Thread.sleep(1)
            runCurrent()
        }
    }

    /** A lifecycle owner that starts in STARTED and lets the test move its state off the main thread. */
    private class StartedLifecycleOwner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.STARTED }
    }

    private class TestActivitySubscription(
        val latest: TimelinePageFfi = TimelinePageFfi(emptyList(), true, false),
        val older: TimelinePageFfi = TimelinePageFfi(emptyList(), false, true),
        private val jumpPages: Map<String, TimelinePageFfi> = emptyMap(),
        private var notReadyJumps: Int = 0,
    ) : ConversationTimelineSubscriptionHandle {
        val jumps = mutableListOf<String>()

        /**
         * Answers the first [notReadyJumps] jumps NOT_READY, like MDK while it prepares the window, then recenters on a
         * row in [jumpPages], or reports the row missing like MDK does for one it no longer keeps.
         */
        override suspend fun jumpToMessage(messageIdHex: String): ConversationJumpOutcome {
            jumps += messageIdHex
            val page = jumpPages[messageIdHex]
            return when {
                notReadyJumps > 0 -> {
                    notReadyJumps--
                    val notReady = TimelinePageOutcome.Unchanged(ConversationWindowUnchangedReason.NOT_READY, null)
                    ConversationJumpOutcome.Window(notReady)
                }
                page == null -> ConversationJumpOutcome.Missing
                else -> ConversationJumpOutcome.Window(TimelinePageOutcome.Advanced(page))
            }
        }

        val updates = Channel<TimelinePageFfi>(Channel.UNLIMITED)

        /** When set, an Older request waits for this outcome instead of advancing at once. */
        var olderOutcome: CompletableDeferred<TimelinePageOutcome>? = null
        val teardown = CopyOnWriteArrayList<String>()
        var snapshotReads = 0
            private set

        /** Returns the latest page and counts the read, so a test can prove a cancelled open never read it. */
        override fun snapshot(): TimelinePageFfi {
            snapshotReads += 1
            return latest
        }

        /** Delivers the pages a test sends on [updates], ending when the channel closes. */
        override suspend fun nextWindow(): TimelinePageFfi? = updates.receiveCatching().getOrNull()

        /** Pages back to the fixed older page, or waits for [olderOutcome] when a test sets one. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome {
            val held = olderOutcome ?: return TimelinePageOutcome.Advanced(older)
            return held.await()
        }

        /** Pages forward to the latest page. */
        override suspend fun paginateForwards(count: UInt): TimelinePageOutcome = TimelinePageOutcome.Advanced(latest)

        /** Records cancellation so tests can check teardown order. */
        override suspend fun cancel() {
            teardown += "cancel"
        }

        /** Records the close so tests can check teardown order. */
        override fun close() {
            teardown += "close"
        }
    }
}
