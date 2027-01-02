package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.currentTurn
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Sender history can establish the order of turns that never appear together on screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentHistoryOrderTest : AgentStopRoutesCase() {
    /** A successor first met after it expires still ends the predecessor on another page. */
    @Test
    fun anExpiredSuccessorOnAnotherPageStillRefusesStopForItsPredecessor() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n0", "new", 8)
        val replacement = claude.turn("n1", "new", 9).finished().copy(retentionExpiresAt = 10uL)
        native.records = sessions + earlier
        native.failingSenders += claude.sender
        open(loaded = native.records)
        await { working.map { it.rowId } == listOf(earlier.messageIdHex) }

        composeRule.runOnIdle {
            pushOffPage(earlier)
            putOnPage(replacement)
            activity.show(claude.sender)
        }
        await { pagesOpened == 1 }
        settle()
        val earlierItem = checkNotNull(controller.agentTimeline.itemFor(earlier))
        val over = controller.agentTimeline.sessionReads.over
        assertTrue("An expired successor still ends the predecessor", earlierItem in over)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertEquals(0, stops(claude))

        composeRule.runOnIdle { takeFromChat(replacement) }
        settle()
        recoverReads(claude)
        assertTrue(earlierItem in over)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        val sent =
            CoroutineScope(Dispatchers.Main).async {
                controller.sendAgentRequest(earlierItem, AgentRequest.Interrupt(words = "Stop"), "token")
            }
        await { sent.isCompleted }
        assertNull(runBlocking { sent.await() })
        assertStopped()
    }

    /** A shared history read beats the earlier turn's newer timestamp, even while later reads fail. */
    @Test
    fun aSenderHistoryReadKeepsTheNewTurnWorkingWhenActivityMeetsTheOlderOne() {
        assertSenderHistoryKeepsTheNewTurnWorking(runningAt = 8)
    }

    /** Native sequence also beats row ID when two turns have the same timestamp. */
    @Test
    fun aSenderHistoryReadKeepsTheNewTurnWorkingWhenBothTurnsShareASecond() {
        assertSenderHistoryKeepsTheNewTurnWorking(runningAt = 20)
    }

    /** A pre-upgrade turn first shown on an older page cannot replace a live post-upgrade turn. */
    @Test
    fun anExpiredTurnFromBeforeAnUpgradeCannotHideTheCurrentTurn() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n9", "new", 20).finished().copy(sourceEpoch = 40uL, retentionExpiresAt = 21uL)
        val running = claude.turn("n1", "new", 30).copy(sourceEpoch = 1uL)
        native.records = sessions + earlier + running
        open(loaded = sessions)
        await { working.map { it.rowId } == listOf(running.messageIdHex) }
        settle()

        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            native.offPage += running.messageIdHex
            activity.show(claude.sender)
        }
        await {
            val met = activity.sessions?.metTurns.orEmpty()
            met[claude.sender].orEmpty().any { it.rowId == earlier.messageIdHex }
        }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })
        assertEquals(1, stops(claude))

        recoverReads(claude)
        detailsStop(claude).performClick()
        assertStopped(running)
    }

    @Test
    fun anActivityReplacementAfterAnUpgradeKeepsStopWhileSenderReadsFail() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n9", "new", 20).copy(sourceEpoch = 40uL)
        val running = claude.turn("n1", "new", 25).copy(sourceEpoch = 1uL)
        native.records = sessions + earlier
        open(loaded = sessions)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turns
                ?.singleOrNull()
                ?.rowId == earlier.messageIdHex
        }
        settle()

        composeRule.runOnIdle { activity.show(claude.sender) }
        await {
            activity.sessions
                ?.metTurns
                ?.get(claude.sender)
                .orEmpty()
                .any { it.rowId == earlier.messageIdHex }
        }
        settle()

        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            putOnPage(running)
        }
        await {
            activity.sessions
                ?.metTurns
                ?.get(claude.sender)
                .orEmpty()
                .any { it.rowId == running.messageIdHex }
        }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })
        assertEquals(1, stops(claude))

        recoverReads(claude)
        detailsStop(claude).performClick()
        assertStopped(running)
    }

    @Test
    fun aRebuiltSenderReadAcceptsAWithdrawnSessionVersion() {
        val session = claude.session("new", 1)
        val original = claude.turn("n1", "new", 20)
        val moved = claude.turn("n1", "other", 20, version = 2)
        native.records = listOf(session, original)
        open(loaded = native.records)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == original.messageIdHex
        }
        composeRule.onNodeWithTag(original.messageIdHex).performClick()
        await { stops(claude) == 1 }

        composeRule.runOnIdle {
            native.put(moved)
            load(listOf(session))
        }
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.namedSession == "other"
        }
        settle()

        composeRule.runOnIdle {
            native.records = listOf(session, original)
            activity.sessions?.refresh()
        }
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.namedSession == "new"
        }
        settle()
        assertEquals(listOf("new"), working.map { it.namedSession })
        assertEquals("Open details must use the restored session", 1, stops(claude))
        detailsStop(claude).performClick()
        assertStopped(original)
    }

    @Test
    fun openDetailsRecoverWhenAnInvalidatedTurnReturnsDuringAStreamGap() {
        val sessions = listOf(claude.session("c", 1))
        val running = claudeTurn
        native.records = sessions + running
        open()
        await { native.openStreams == 1 && working.singleOrNull()?.rowId == running.messageIdHex }
        composeRule.onNodeWithTag(running.messageIdHex).performClick()
        await { stops(claude) == 1 }

        composeRule.runOnIdle {
            native.remove(running, TimelineRemoveReasonFfi.INVALIDATED)
            load(sessions)
        }
        val reads = controller.agentTimeline.sessionReads
        await { running.messageIdHex in reads.projectionRemovals && stops(claude) == 0 }
        val before = reads.latest.getValue(claude.sender).began
        composeRule.runOnIdle {
            native.endStreams()
            native.records = sessions + running
        }
        await { native.openStreams == 1 && reads.latest.getValue(claude.sender).began > before }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })
        assertEquals("Open details must offer Stop after the native read sees the turn again", 1, stops(claude))
        detailsStop(claude).performClick()
        assertStopped(running)
    }

    /** A restored successor from a different epoch still ends its predecessor once native history prunes it. */
    @Test
    fun aSuccessorRestoredDuringAStreamGapStillEndsItsPredecessorAfterPruning() {
        assertRestoredSuccessorEndsPredecessor(resumeLookup = false)
    }

    /** The nearby lookup can rebuild history before the selector reads and restores the returned turn. */
    @Test
    fun aSuccessorRestoredOnAResumedReadStillEndsItsPredecessorAfterPruning() {
        assertRestoredSuccessorEndsPredecessor(resumeLookup = true)
    }

    @Test
    fun anUnshownReturnedSuccessorStillEndsItsPredecessorAfterPruning() {
        assertRestoredSuccessorEndsPredecessor(resumeLookup = true, showSuccessor = false)
    }

    /** A later native result can end the predecessor while the successor is still outside both windows. */
    @Test
    fun aWindowOnlyRemovalStillLetsAReturnedSuccessorEndItsPredecessor() {
        assertRestoredSuccessorEndsPredecessor(resumeLookup = true, showSuccessor = false, projectionRemoval = false)
    }

    @Test
    fun detailsBeforeTheSelectorPublishesItsReadCannotEraseARestoredEnding() {
        assertRestoredSuccessorEndsPredecessor(resumeLookup = true, readDetailsBeforePublishing = true)
    }

    private fun assertRestoredSuccessorEndsPredecessor(
        resumeLookup: Boolean,
        showSuccessor: Boolean = true,
        projectionRemoval: Boolean = true,
        readDetailsBeforePublishing: Boolean = false,
    ) {
        val session = claude.session("c", 1)
        val predecessor = claude.turn("n9", "c", 20).copy(sourceEpoch = 40uL)
        val successor = claude.turn("n1", "c", 25).copy(sourceEpoch = 1uL)
        val otherSession = claude.session("other", 26)
        val otherTurn = claude.turn("other-1", "other", 27)
        val other = if (showSuccessor) emptyList() else listOf(otherSession, otherTurn)
        val returned = if (showSuccessor) successor else successor.finished()
        val shown = other.lastOrNull() ?: successor
        native.records = listOf(session, successor)
        prepareConversation(native.records)
        val reads = controller.agentTimeline.sessionReads
        val account = checkNotNull(controller.conversationAccountRef)
        val history = state.retainedConversationStates.agentHistory(account, session.groupIdHex)
        history.streamOpened()
        val initial = readClaudeTurn(AgentSelectorRead(null, null, 0uL))
        assertEquals(successor.messageIdHex, initial.turn?.rowId)
        reads.finish(claude.sender, initial)

        val removed = setOf(successor.messageIdHex)
        if (projectionRemoval) reads.projectionRemovals.note(removed, emptySet(), reads.nextSerial)
        reads.learn(emptyList(), left = removed)
        load(listOf(session))
        history.streamClosed()
        native.records = listOf(session, predecessor, returned) + other
        history.streamOpened()
        if (resumeLookup) {
            val nearby = runBlocking { controller.readAgentSession(claude.sender) }
            assertEquals(shown.messageIdHex, nearby?.turn?.rowId)
        }

        val restoring = readClaudeTurn(initial)
        val old = checkNotNull(controller.agentTimeline.itemFor(predecessor))
        assertEquals(shown.messageIdHex, restoring.turn?.rowId)
        if (!showSuccessor) assertTrue(restoring.turns.none { it.rowId == successor.messageIdHex })
        assertEquals(projectionRemoval, successor.messageIdHex in reads.projectionRemovals)
        assertTrue(successor.messageIdHex in reads.absentRows)
        assertTrue("The restoring read must record the successor as ending its predecessor", old in reads.over)
        if (readDetailsBeforePublishing) assertDetailsPreserveEnding(old, successor.messageIdHex)
        reads.finish(claude.sender, restoring)
        assertTrue(successor.messageIdHex !in reads.projectionRemovals)
        assertEquals(
            "A successor outside both windows keeps its window-only removal when the read publishes",
            !projectionRemoval,
            successor.messageIdHex in reads.absentRows,
        )

        native.remove(returned)
        load(native.records)
        val afterPruning = readClaudeTurn(restoring)
        reads.finish(claude.sender, afterPruning)
        assertTrue(old in reads.over)
        val working = mergeAgentTurns(listOf(old), reads.latest, reads.met, over = reads.over)
        assertTrue(working.none { it.rowId == old.rowId })
        val sent = runBlocking { controller.sendAgentRequest(old, AgentRequest.Interrupt(words = "Stop"), "token") }
        assertNull(sent)
        assertStopped()
    }

    private fun assertDetailsPreserveEnding(
        old: AgentItem,
        successorId: String,
    ) {
        val details =
            runBlocking {
                controller.lookUpAgentRows(claude.sender, listOf(old)) {
                    currentTurn(old) to newest(AGENT_TURN_ITEM, old.namedSession)
                }
            }
        val (running, newest) = checkNotNull(details)
        assertNull(running)
        assertEquals(successorId, newest?.messageIdHex)
        val over = controller.agentTimeline.sessionReads.over
        assertTrue("The details lookup must keep the ending until the selector publishes", old in over)
    }

    /** Runs the full selector without publishing its result. */
    private fun readClaudeTurn(previous: AgentSelectorRead): AgentSelectorRead {
        val serial = controller.agentTimeline.sessionReads.begin()
        return checkNotNull(runBlocking { controller.readAgentSessionAndTurn(claude.sender, previous, serial) })
    }

    /** Rebuilding a lookup with a removed successor still in its known turns cannot bring back the ending. */
    @Test
    fun anUnseenInvalidatedSuccessorCannotHideStopWhenHistoryRebuilds() {
        val session = claude.session("c", 1)
        val predecessor = claudeTurn
        val successor = claude.turn("c2", "c", 12)
        native.records = listOf(session, predecessor, successor)
        prepareConversation(native.records)
        val timeline = controller.agentTimeline
        val reads = timeline.sessionReads
        val account = checkNotNull(controller.conversationAccountRef)
        val history = state.retainedConversationStates.agentHistory(account, session.groupIdHex)
        history.streamOpened()
        val initial =
            runBlocking {
                controller.readAgentSessionAndTurn(claude.sender, AgentSelectorRead(null, null, 0uL), reads.begin())
            }
        assertEquals(successor.messageIdHex, initial?.turn?.rowId)
        reads.finish(claude.sender, initial)

        val removed = setOf(successor.messageIdHex)
        reads.projectionRemovals.note(removed, emptySet(), reads.nextSerial)
        reads.learn(emptyList(), left = removed)
        native.records = listOf(session, predecessor)
        load(native.records)
        history.streamClosed()
        history.streamOpened()

        val first = checkNotNull(timeline.itemFor(predecessor))
        assertTrue(reads.turnsToCheck(claude.sender, listOf(first)).any { it.rowId == successor.messageIdHex })
        val reopened =
            runBlocking {
                controller.readAgentSessionAndTurn(claude.sender, checkNotNull(initial), reads.begin())
            }
        reads.finish(claude.sender, reopened)
        assertTrue("The removed turn must not count as ending evidence", first !in reads.over)
        assertEquals(
            listOf(predecessor.messageIdHex),
            mergeAgentTurns(listOf(first), reads.latest, reads.met, over = reads.over).map { it.rowId },
        )
        runBlocking { controller.sendAgentRequest(first, AgentRequest.Interrupt(words = "Stop"), "token") }
        assertStopped(predecessor)
    }

    @Test
    fun anActivityPageDoesNotWithdrawARestoredSuccessorAgain() =
        runBlocking {
            val session = claude.session("c", 1)
            val predecessor = claudeTurn
            val successor = claude.turn("c2", "c", 12)
            native.records = listOf(session, predecessor, successor)
            prepareConversation(listOf(session, predecessor))
            val timeline = controller.agentTimeline
            val reads = timeline.sessionReads
            val old = checkNotNull(timeline.itemFor(predecessor))
            val removed = setOf(successor.messageIdHex)
            reads.projectionRemovals.note(removed, emptySet(), reads.nextSerial)
            reads.learn(emptyList(), left = removed)
            val previous = AgentSelectorRead(null, null, 0uL)
            val restored = controller.readAgentSessionAndTurn(claude.sender, previous, reads.begin())
            reads.finish(claude.sender, restored)
            assertTrue(old in reads.over)
            assertTrue(successor.messageIdHex !in reads.absentRows)

            native.offPage = removed
            val history = ActivityHistoryWindow()
            val sessions = ConversationAgentSessions(controller) { listOf(claude.sender) }
            val account = checkNotNull(controller.conversationAccountRef)
            val collection = launch { history.collect { openLatestAgentActivity(state, controller, account) } }
            withTimeout(5_000L) { while (history.page == null) delay(10L) }
            val shown = CompletableDeferred<AgentPageTurns>()
            val following =
                launch {
                    history.followTurns(sessions, start = AgentPageTurns(gone = removed)) { page, _ ->
                        shown.complete(page)
                    }
                }
            assertEquals(removed, withTimeout(5_000L) { shown.await() }.gone)
            following.cancelAndJoin()
            collection.cancelAndJoin()
            assertTrue("The page must not report the same removal twice", successor.messageIdHex !in reads.absentRows)
            assertTrue(old in reads.over)
        }

    @Test
    fun loadedDeadlineOnlyUpdateSurvivesWhenTheTurnLeavesTheTranscript() {
        val session = claude.session("new", 1)
        val running = claude.turn("n1", "new", 20)
        native.records = listOf(session, running)
        open(loaded = native.records)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turn
                ?.rowId == running.messageIdHex
        }
        settle()

        val expiresAt = unixSecondsNow() + 120uL
        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            load(listOf(session, running.copy(retentionExpiresAt = expiresAt)))
        }
        await {
            activity.sessions
                ?.metTurns
                ?.get(claude.sender)
                .orEmpty()
                .any { it.rowId == running.messageIdHex && it.expiresAt == expiresAt }
        }
        composeRule.runOnIdle { load(listOf(session)) }
        settle()
        assertEquals(expiresAt, working.single().expiresAt)
    }

    @Test
    fun overlappingWindowsKeepTheNativePredecessorFromEndingTheCurrentTurn() {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n9", "new", 20).finished().copy(sourceEpoch = 5uL)
        val middle = claude.turn("n2", "new", 7).finished().copy(sourceEpoch = 5uL)
        val running = claude.turn("n1", "new", 8).copy(sourceEpoch = 5uL)
        native.records = sessions + running
        open(loaded = sessions)
        await { working.map { it.rowId } == listOf(running.messageIdHex) }
        settle()

        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            val timeline = controller.agentTimeline
            val first = checkNotNull(timeline.itemFor(earlier))
            val between = checkNotNull(timeline.itemFor(middle))
            val last = checkNotNull(timeline.itemFor(running))
            timeline.sessionReads.learn(listOf(between, last), orderedTurns = listOf(between, last))
            timeline.sessionReads.learn(listOf(first), orderedTurns = listOf(first, between))
            activity.show(claude.sender, last)
        }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })
        assertEquals(1, stops(claude))
    }

    @Test
    fun aDelayedActivityPageCannotRestoreAnInvalidatedReplacement() {
        val earlier = claudeTurn
        val replacement = claude.turn("c2", "c", 12)
        val sessions = listOf(claude.session("c", 1))
        native.records = sessions + earlier
        open(loaded = sessions)
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turns
                ?.singleOrNull()
                ?.rowId == earlier.messageIdHex
        }
        settle()

        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            native.put(replacement)
            native.remove(replacement, TimelineRemoveReasonFfi.INVALIDATED)
        }
        val timeline = controller.agentTimeline
        await { replacement.messageIdHex in timeline.sessionReads.projectionRemovals }
        composeRule.runOnIdle {
            val first = checkNotNull(timeline.itemFor(earlier))
            val stale = checkNotNull(timeline.itemFor(replacement))
            timeline.sessionReads.learn(listOf(stale), orderedTurns = listOf(first, stale))
            activity.show(claude.sender, first)
        }
        settle()
        assertEquals(listOf(earlier.messageIdHex), working.map { it.rowId })
        assertEquals(1, stops(claude))
        assertTrue(replacement.messageIdHex in timeline.sessionReads.absentRows)

        recoverReads(claude)
        detailsStop(claude).performClick()
        assertStopped(earlier)
    }

    /** A removal takes away the composer Stop while its loaded messages still show the old row. */
    @Test
    fun anInvalidatedLoadedTurnDoesNotKeepTheComposerStop() {
        val sessions = listOf(claude.session("c", 1))
        val running = claudeTurn
        native.records = sessions + running
        open()
        await { native.openStreams == 1 && working.singleOrNull()?.rowId == running.messageIdHex }
        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            native.remove(running, TimelineRemoveReasonFfi.INVALIDATED)
        }
        val timeline = controller.agentTimeline
        await { running.messageIdHex in timeline.sessionReads.projectionRemovals }
        settle()
        assertTrue(timeline.rows.usableTurns().any { it.rowId == running.messageIdHex })
        assertEquals("An invalidated turn must lose Working and Stop", emptyList<String>(), working.map { it.rowId })
    }

    @Test
    fun openDetailsRecoverStopWhenTheReplacementIsInvalidatedDuringReadFailure() {
        val earlier = claudeTurn
        val replacement = claude.turn("c2", "c", 12)
        val sessions = listOf(claude.session("c", 1))
        native.records = sessions + earlier
        open()
        await {
            activity.sessions
                ?.read(claude.sender)
                ?.turns
                ?.singleOrNull()
                ?.rowId == earlier.messageIdHex
        }
        composeRule.onNodeWithTag(earlier.messageIdHex).performClick()
        await { stops(claude) == 1 }

        composeRule.runOnIdle { putOnPage(replacement) }
        await { stops(claude) == 0 }
        settle()
        composeRule.runOnIdle {
            native.failingSenders += claude.sender
            native.remove(replacement, TimelineRemoveReasonFfi.INVALIDATED)
        }
        await { working.map { it.rowId } == listOf(earlier.messageIdHex) }
        settle()
        assertEquals(1, stops(claude))

        recoverReads(claude)
        detailsStop(claude).performClick()
        assertStopped(earlier)
    }

    private fun assertSenderHistoryKeepsTheNewTurnWorking(runningAt: Int) {
        val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
        val earlier = claude.turn("n9", "new", 20).finished().copy(sourceEpoch = 5uL, retentionExpiresAt = 21uL)
        val running = claude.turn("n1", "new", runningAt).copy(sourceEpoch = 5uL)
        native.records = sessions + earlier + running
        open(loaded = sessions)
        await { activity.sessions?.read(claude.sender) != null }
        settle()
        assertEquals(listOf(running.messageIdHex), working.map { it.rowId })

        native.failingSenders += claude.sender
        val oldItem = checkNotNull(controller.agentTimeline.itemFor(earlier))
        val runningItem = checkNotNull(controller.agentTimeline.itemFor(running))
        val reads = controller.agentTimeline.sessionReads
        repeat(2) {
            composeRule.runOnIdle { reads.learn(listOf(oldItem), orderedTurns = listOf(oldItem)) }
            settle()
            assertEquals(
                "Activity must keep the turn found by the sender-history read",
                listOf(runningItem.rowId),
                working.map { it.rowId },
            )
            assertTrue(runningItem !in reads.over)
        }
        composeRule.runOnIdle { activity.show(claude.sender, runningItem) }
        settle()
        assertEquals(1, stops(claude))

        composeRule.runOnIdle { takeFromChat(earlier) }
        settle()
        recoverReads(claude)
        assertEquals(listOf(runningItem.rowId), working.map { it.rowId })
        assertEquals(1, stops(claude))
        detailsStop(claude).performClick()
        assertStopped(running)
    }
}
