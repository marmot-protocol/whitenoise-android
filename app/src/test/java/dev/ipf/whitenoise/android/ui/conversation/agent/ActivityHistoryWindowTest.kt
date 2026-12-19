package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.AgentItemStateFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.whitenoise.android.core.agent.AgentItemReader
import dev.ipf.whitenoise.android.core.agent.AgentItemState
import dev.ipf.whitenoise.android.state.AgentTimelinePresentation
import dev.ipf.whitenoise.android.state.ConversationTimelineSubscriptionHandle
import dev.ipf.whitenoise.android.state.TimelinePageOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityHistoryWindowTest {
    /** The window pages both ways, follows live updates and cancels then closes its handle when collection ends. */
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
            assertNull(history.page)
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

    private class TestActivitySubscription(
        val latest: TimelinePageFfi = TimelinePageFfi(emptyList(), true, false),
    ) : ConversationTimelineSubscriptionHandle {
        val older = TimelinePageFfi(emptyList(), false, true)
        val updates = Channel<TimelinePageFfi>(Channel.UNLIMITED)
        val teardown = mutableListOf<String>()
        var snapshotReads = 0
            private set

        /** Returns the latest page and counts the read, so a test can prove a cancelled open never read it. */
        override fun snapshot(): TimelinePageFfi {
            snapshotReads += 1
            return latest
        }

        /** Delivers the pages a test sends on [updates], ending when the channel closes. */
        override suspend fun nextWindow(): TimelinePageFfi? = updates.receiveCatching().getOrNull()

        /** Pages back to the fixed older page. */
        override suspend fun paginateBackwards(count: UInt): TimelinePageOutcome = TimelinePageOutcome.Advanced(older)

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
