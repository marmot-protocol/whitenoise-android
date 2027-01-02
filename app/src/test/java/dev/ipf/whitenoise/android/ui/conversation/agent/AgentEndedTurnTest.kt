package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.ui.test.onAllNodesWithText
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.whitenoise.android.core.agent.AgentRequest
import dev.ipf.whitenoise.android.state.AGENT_TURN_ITEM
import dev.ipf.whitenoise.android.state.AgentRowLookup
import dev.ipf.whitenoise.android.state.sendAgentRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A turn left open is over once a later one took its place or its session closed, wherever the chat learned of that and
 * whatever became of the rows since: nothing shows it as work, and a Stop for it does not leave.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1200dp-mdpi")
class AgentEndedTurnTest : AgentStopRoutesCase() {
    private val left = claude.turn("n0", "new", 8)
    private val later = claude.turn("n1", "new", 9).finished()
    private val sessions = listOf(claude.session("old", 0), claude.session("new", 1))
    private val old = claude.turn("n0", "new", 8).finished().copy(sourceEpoch = 40uL)
    private val upgraded = claude.turn("n1", "new", 9).copy(sourceEpoch = 1uL)

    /** A Stop was refused for a later turn that no surface had heard of. Its expiry admits no other Stop. */
    @Test
    fun aReplacementThatOnlyAStopMetStillCounts() {
        native.records = sessions + left
        openAndRead(loaded = native.records)
        native.records += later
        sendStop(left)
        assertStopped()
        native.records -= later
        sendStop(left)
        assertStopped()
    }

    @Test
    fun aSameSecondTranscriptReplacementStaysEndedWhileHistoryFails() {
        val first = claude.turn("n9", "new", 8).copy(sourceEpoch = 5uL)
        val replacement =
            claude.turn("n1", "new", 8).finished().copy(sourceEpoch = 5uL, retentionExpiresAt = 10uL)
        assertTranscriptReplacementStaysEnded(first, replacement)
    }

    /** The transcript keeps MDK's order even if the successor starts in a new epoch after the clock goes back. */
    @Test
    fun aCrossEpochTranscriptReplacementStaysEndedWhileHistoryFails() {
        val first = claude.turn("n9", "new", 20).copy(sourceEpoch = 5uL)
        val replacement =
            claude.turn("n1", "new", 8).finished().copy(sourceEpoch = 6uL, retentionExpiresAt = 10uL)
        assertTranscriptReplacementStaysEnded(first, replacement)
    }

    @Test
    fun aNamedSessionReplacesTheSessionlessTranscriptTurnWhileHistoryFails() {
        val first = claude.turn("n9", null, 20).copy(sourceEpoch = 5uL)
        val replacement =
            claude.turn("n1", "new", 8).finished().copy(sourceEpoch = 6uL, retentionExpiresAt = 10uL)
        assertTranscriptReplacementStaysEnded(first, replacement)
    }

    /** A chat upgrade can reuse an epoch even though MDK orders the newer turn after the clock rollback. */
    @Test
    fun anOrderedTranscriptKeepsTheNewTurnWorkingAfterAnEpochRepeats() {
        val first = claude.turn("n9", "new", 20).copy(sourceEpoch = 5uL)
        val replacement = claude.turn("n1", "new", 8).copy(sourceEpoch = 5uL)
        native.records = sessions + first + replacement
        native.failingSenders += claude.sender
        open(loaded = sessions)
        composeRule.runOnIdle { load(native.records, authoritative = true) }
        settle()

        val firstItem = checkNotNull(controller.agentTimeline.itemFor(first))
        val replacementItem = checkNotNull(controller.agentTimeline.itemFor(replacement))
        assertTrue(firstItem in controller.agentTimeline.sessionReads.over)
        assertEquals(listOf(replacement.messageIdHex), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender, replacementItem) }
        settle()
        assertEquals(1, stops(claude))

        // A later reload without authoritative ranks must keep the order already established.
        composeRule.runOnIdle { load(native.records) }
        settle()
        assertEquals(listOf(replacement.messageIdHex), working.map { it.rowId })
        assertEquals(1, stops(claude))
    }

    /** The ordered transcript proves the replacement and its expiry cannot restore the earlier turn's Stop. */
    private fun assertTranscriptReplacementStaysEnded(
        first: TimelineMessageRecordFfi,
        replacement: TimelineMessageRecordFfi,
    ) {
        native.records = sessions + first
        native.failingSenders += claude.sender
        open(loaded = native.records)
        await { working.map { it.rowId } == listOf(first.messageIdHex) }
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(1, stops(claude))

        composeRule.runOnIdle {
            native.put(replacement)
            load(sessions + first + replacement, authoritative = true)
        }
        settle()
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        composeRule.runOnIdle { activity.show(claude.sender, item) }
        settle()
        assertTrue(item in controller.agentTimeline.sessionReads.over)
        assertEquals(1, composeRule.onAllNodesWithText("Ended ·", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, stops(claude))
        composeRule.runOnIdle {
            takeFromChat(replacement)
            load(sessions + first, authoritative = true)
        }
        settle()
        assertTrue(item in controller.agentTimeline.sessionReads.over)
        assertEquals(0, stops(claude))
        recoverReads(claude)
        assertOver(first)
    }

    /** A single Activity page proves a cross-epoch replacement without a separate sender-history read. */
    @Test
    fun aCrossEpochActivityReplacementHasNoStopWhileHistoryFails() {
        assertActivityReplacementHasNoStop(later.copy(sourceEpoch = 6uL))
    }

    @Test
    fun anAlreadyExpiredActivityReplacementHasNoStopWhileHistoryFails() {
        val replacement = later.copy(sourceEpoch = 6uL, retentionExpiresAt = 10uL)
        val first = assertActivityReplacementHasNoStop(replacement)
        change { takeFromChat(replacement) }
        recoverReads(claude)
        assertOver(first)
    }

    /** The Activity page proves that the returned turn ended, even if its [replacement] is hidden. */
    private fun assertActivityReplacementHasNoStop(replacement: TimelineMessageRecordFfi): TimelineMessageRecordFfi {
        val first = left.copy(sourceEpoch = 5uL)
        native.records = sessions + first + replacement
        native.failingSenders += claude.sender
        open(loaded = sessions)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { pagesOpened == 1 }
        settle()

        val turn = checkNotNull(controller.agentTimeline.itemFor(first))
        composeRule.runOnIdle { activity.show(claude.sender, turn) }
        settle()
        assertTrue(turn in controller.agentTimeline.sessionReads.over)
        assertEquals(1, composeRule.onAllNodesWithText("Ended ·", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, stops(claude))
        return first
    }

    @Test
    fun aPartialHistoryRefreshKeepsWindowOrderAfterPruning() {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = later.copy(sourceEpoch = 6uL, retentionExpiresAt = 10uL)
        native.records = sessions + first + replacement
        native.failingSenders += claude.sender
        open(loaded = sessions)
        composeRule.runOnIdle { load(native.records, authoritative = true) }
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        val over = controller.agentTimeline.sessionReads.over
        await { item in over }
        composeRule.runOnIdle { load(sessions + first) }

        val history = AgentRowLookup(first.groupIdHex, claude.sender)
        composeRule.runOnIdle {
            history.look({ TimelinePageFfi(sessions + replacement, hasMoreBefore = true, hasMoreAfter = false) }) {
                noting(controller, native.marmot(), listOf(item)) {
                    assertEquals(replacement.messageIdHex, newest(AGENT_TURN_ITEM)?.messageIdHex)
                }
            }
            assertTrue("History seeing only the successor must keep the known order", item in over)
        }

        change { takeFromChat(replacement) }
        recoverReads(claude)
        assertOver(first)
    }

    @Test
    fun aTurnFirstReadAfterItsKnownSameEpochSuccessorExpiresIsOver() {
        assertFirstReadAfterKnownSuccessorExpires(left.copy(sourceEpoch = 5uL))
    }

    @Test
    fun aSessionlessTurnFirstReadAfterItsNamedSuccessorExpiresIsOver() {
        assertFirstReadAfterKnownSuccessorExpires(claude.turn("n0", null, 8).copy(sourceEpoch = 5uL))
    }

    /** A later turn retained in memory can end [first] when history reads it for the first time. */
    private fun assertFirstReadAfterKnownSuccessorExpires(first: TimelineMessageRecordFfi) {
        val replacement = claude.turn("n1", "new", 902).copy(sourceEpoch = 5uL)
        val recent = listOf(claude.session("new", 901), replacement)
        native.records = listOf(first) + claude.messages(800, from = 100) + recent
        native.offPage = setOf(first.messageIdHex)
        openAndRead(loaded = recent)
        assertEquals(listOf(replacement.messageIdHex), working.map { it.rowId })
        assertEquals(0, native.olderPages(claude.sender))

        change { takeFromChat(replacement) }
        assertOver(first)
    }

    @Test
    fun aFailedPresenceCheckRetriesAndRefusesStopUntilItKnows() {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = claude.turn("n1", "new", 902).copy(sourceEpoch = 5uL)
        val recent = listOf(claude.session("new", 901), replacement)
        native.records = listOf(first) + claude.messages(800, from = 100) + recent
        native.offPage = setOf(first.messageIdHex)
        openAndRead(loaded = recent)
        assertEquals(0, native.olderPages(claude.sender))

        val failures = native.failures
        native.failingWhen = { it.sender == null && it.since == replacement.timelineAt }
        change { takeFromChat(replacement) }
        await { native.failures > failures }
        sendStop(first)
        assertStopped()

        val afterStop = native.failures
        await { native.failures > afterStop }
        native.failingWhen = { false }
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        await { item in controller.agentTimeline.sessionReads.over }
        assertOver(first)
    }

    /** The turn that took its place expired. A third one that started then and was deleted does not bring it back. */
    @Test
    fun aDeletedTurnDoesNotUndoAnEarlierReplacement() {
        native.records = sessions + left + later
        openAndRead(loaded = sessions + left)
        change { takeFromChat(later) }
        val third = claude.turn("n2", "new", 10)
        composeRule.runOnIdle { native.put(third) }
        await { working.map { it.rowId } == listOf(third.messageIdHex) }
        settle()
        change { native.put(third.copy(deleted = true)) }
        assertOver(left)
    }

    /** A turn on an older page of the activity log is over by the later one on the latest page, while reads fail. */
    @Test
    fun aTurnOnAnOlderPageHasNoStopOnceTheLatestPageShowsALaterOne() {
        assertOverFromTheLog(offLatestPage = setOf(left.messageIdHex))
    }

    /** So is one whose successor is on an older page too, when the turn itself is opened from the chat. */
    @Test
    fun aLoadedTurnHasNoStopOnceAnOlderPageShowsALaterOne() {
        assertOverFromTheLog(offLatestPage = setOf(left.messageIdHex, later.messageIdHex), loaded = sessions + left)
    }

    /** Reads see the later turn but fail further back, and it has expired once one succeeds. */
    @Test
    fun aReplacementMetByAFailedReadStillCounts() {
        native.records = sessions + left + claude.messages(250, from = 9) + claude.turn("n1", "new", 300).finished()
        native.failingOlderPages = true
        open(loaded = sessions + left)
        settle()
        assertTrue("no read failed", native.failures > 0)
        native.failingOlderPages = false
        change { takeFromChat(native.records.last()) }
        assertOver(left)
    }

    /** The row of a closed session with a turn left open is sent again while the agent works in a newer session. */
    @Test
    fun aClosedSessionThatChangesStaysClosed() {
        val closed = claude.session("old", 0).finished()
        val open = claude.turn("o1", "old", 2)
        val running = claude.turn("n1", "new", 9)
        native.records = listOf(closed, open, claude.session("new", 5), running)
        openAndRead(loaded = native.records.takeLast(2))
        val again = claude.session("old", 0, version = 3)
        change { native.put(again.finished()) }
        change { native.remove(closed) }
        change { native.put(claude.turn("n1", "new", 9, version = 2).finished()) }
        assertOver(open)
    }

    @Test
    fun aTurnMovedToAnotherSessionCanBeStoppedAfterItsOldReplacementWasPruned() {
        native.records = sessions + left + later
        openAndRead(loaded = sessions + left)
        change { takeFromChat(later) }
        assertEquals(emptyList<String>(), working.map { it.rowId })

        val moved = claude.turn("n0", "old", 8, version = 2)
        change {
            native.put(moved)
            load(sessions + moved)
        }
        assertWorks(moved)
    }

    /** A transcript update can undo an ending even while the sender history is unavailable. */
    @Test
    fun aReplacementMovedToAnotherSessionRestoresWorking() {
        assertRetaggedReplacementRestoresWorking(showReplacement = true)
    }

    /** The projection stream also sees a replacement move when it is off the transcript. */
    @Test
    fun aReplacementMovedOutsideTheWindowCanBePrunedWithoutHidingStop() {
        assertRetaggedReplacementRestoresWorking(showReplacement = false)
    }

    @Test
    fun aConfirmedEndingIsClearedWhenItsReplacementMoves() {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = later.copy(sourceEpoch = 5uL)
        val moved = claude.turn("n1", "old", 9, version = 2).finished().copy(sourceEpoch = 5uL)
        native.records = sessions + first + replacement
        openAndRead(loaded = native.records)
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        await { activity.sessions?.read(claude.sender)?.hasChecked(item) == true }

        native.failingSenders += claude.sender
        change {
            native.put(moved)
            load(sessions + first + moved)
        }
        await { working.map { it.rowId } == listOf(first.messageIdHex) }
        recoverReads(claude)
        assertWorks(first)
    }

    @Test
    fun aReadStartedBeforeTheReplacementMovedCannotRestoreItsEnding() {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = later.copy(sourceEpoch = 5uL)
        val moved = claude.turn("n1", "old", 9, version = 2).finished().copy(sourceEpoch = 5uL)
        val beforeMove = sessions + first + replacement
        native.records = beforeMove
        native.failingSenders += claude.sender
        open(loaded = beforeMove)
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        val over = controller.agentTimeline.sessionReads.over
        await { item in over }

        val readOldCopy = CountDownLatch(1)
        val publish = CountDownLatch(1)
        val history = AgentRowLookup(first.groupIdHex, claude.sender)
        val reading =
            CoroutineScope(Dispatchers.IO).async {
                runCatching {
                    history.look({ TimelinePageFfi(beforeMove, hasMoreBefore = false, hasMoreAfter = false) }) {
                        noting(controller, native.marmot(), listOf(item)) {
                            check(newest(AGENT_TURN_ITEM)?.messageIdHex == replacement.messageIdHex)
                            readOldCopy.countDown()
                            check(publish.await(15, TimeUnit.SECONDS))
                        }
                    }
                }
            }
        try {
            await { readOldCopy.count == 0L }
            composeRule.runOnIdle {
                native.put(moved)
                load(sessions + first + moved)
            }
            await { item !in over }
            composeRule.runOnIdle {
                takeFromChat(moved)
                load(sessions + first)
            }
        } finally {
            publish.countDown()
        }
        await { reading.isCompleted }
        assertEquals(listOf(first.messageIdHex), working.map { it.rowId })
        recoverReads(claude)
        assertWorks(first)
    }

    /** Starts with a known replacement, then moves its session and prunes it before history recovers. */
    private fun assertRetaggedReplacementRestoresWorking(showReplacement: Boolean) {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = later.copy(sourceEpoch = 5uL)
        val moved = claude.turn("n1", "old", 9, version = 2).finished().copy(sourceEpoch = 5uL)
        native.records = sessions + first + replacement
        native.failingSenders += claude.sender
        open(loaded = native.records)
        settle()
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        val over = controller.agentTimeline.sessionReads.over
        assertTrue(item in over)

        change {
            if (showReplacement) {
                native.records = sessions + first + moved
                load(native.records)
            } else {
                load(sessions + first)
                native.put(moved)
            }
        }
        await { item !in over }
        assertEquals(listOf(first.messageIdHex), working.map { it.rowId })

        change {
            takeFromChat(moved)
            load(sessions + first)
        }
        recoverReads(claude)
        assertWorks(first)
    }

    @Test
    fun aKeptReadThatFailsCannotRestoreADeletedReplacement() {
        native.records = sessions + left + later
        openAndRead(loaded = sessions)
        native.failingWhen = { it.sender == claude.sender && it.since != null }
        val before = native.failures
        change {
            val deleted = later.copy(deleted = true)
            native.put(deleted)
            load(sessions + left + deleted)
        }
        await { native.failures > before }
        settle()
        assertEquals(listOf(left.messageIdHex), working.map { it.rowId })
        native.failingWhen = { false }
        assertWorks(left)
    }

    @Test
    fun aReplacementInvalidatedOutsideTheLoadedWindowStopsCounting() {
        native.records = sessions + left + later
        openAndRead(loaded = sessions + left)
        assertEquals(emptyList<String>(), working.map { it.rowId })

        change { native.remove(later, TimelineRemoveReasonFfi.INVALIDATED) }
        assertWorks(left)
    }

    @Test
    fun invalidatingAConfirmedReplacementReopensThePredecessorWhileReadsFail() {
        val first = left.copy(sourceEpoch = 5uL)
        val replacement = later.copy(sourceEpoch = 5uL)
        native.records = sessions + first + replacement
        openAndRead(loaded = native.records)
        val item = checkNotNull(controller.agentTimeline.itemFor(first))
        await { activity.sessions?.read(claude.sender)?.hasChecked(item) == true }

        native.failingSenders += claude.sender
        change {
            native.remove(replacement, TimelineRemoveReasonFfi.INVALIDATED)
            load(sessions + first)
        }
        await { working.map { it.rowId } == listOf(first.messageIdHex) }
        recoverReads(claude)
        assertWorks(first)
    }

    /** A turn from before the chat's upgrade expired. Epochs started again since, so its own one is the higher. */
    @Test
    fun aTurnAfterAChatUpgradeIsStillStopped() {
        native.records = sessions + old
        openAndRead(loaded = native.records)
        change { takeFromChat(old) }
        change { native.put(upgraded) }
        assertWorks(upgraded)
    }

    /** So is one that the chat's messages showed beside the old one, while no read could tell their order. */
    @Test
    fun aTurnLoadedWithOneFromBeforeTheUpgradeIsStillStopped() {
        native.records = sessions + old + upgraded
        native.offPage = setOf(old.messageIdHex)
        assertWorksOnceGone(old)
    }

    /** Of two turns of one second, MDK has the running one last, although the row ID of the ended one sorts later. */
    @Test
    fun aTurnOfTheSameSecondAsAnEndedOneIsStillStopped() {
        val ended = claude.turn("n9", "new", 9).finished()
        val running = claude.turn("n1", "new", 9)
        native.records = sessions + ended + running
        native.offPage = setOf(ended.messageIdHex)
        assertWorksOnceGone(ended)
    }

    /** A higher epoch on a pruned turn cannot end a post-upgrade turn from the same second. */
    @Test
    fun aTurnInTheSameSecondAsTheChatUpgradeIsStillStopped() {
        assertWorksWhenOldTurnIsPruned(9)
    }

    /** A pre-upgrade turn whose clock reads later also cannot end the current turn. */
    @Test
    fun aTurnAfterAChatUpgradeAndClockRollbackIsStillStopped() {
        assertWorksWhenOldTurnIsPruned(12)
    }

    /** Keeps reads unavailable until the pre-upgrade turn at [second] is pruned. */
    private fun assertWorksWhenOldTurnIsPruned(second: Int) {
        val ended =
            claude.turn("n0", "new", second).finished().copy(
                sourceEpoch = 40uL,
                retentionExpiresAt = second.toULong() + 1uL,
            )
        native.records = sessions + ended + upgraded
        native.failingSenders += claude.sender
        open(loaded = native.records)
        settle()
        change {
            takeFromChat(ended)
            load(native.records)
        }
        recoverReads(claude)
        assertWorks(upgraded)
    }

    /** A turn known from an edit alone moves to before the running one once its first event arrives. */
    @Test
    fun aTurnThatMovedBeforeTheRunningOneDidNotEndIt() {
        val edited = claude.turn("n1", "new", 9).finished().copy(agentItemFirstEventMissing = true)
        native.records = sessions + left + edited
        openAndRead(loaded = sessions + left)
        change {
            native.move(claude.turn("n1", "new", 7).finished(), index = sessions.size)
            native.remove(edited)
        }
        assertWorks(left)
    }

    /** The later turn is deleted while no read works, so the one before it counts again at once. */
    @Test
    fun aDeletedReplacementCountsNoLongerWhileReadsFail() {
        native.records = sessions + left + later
        native.failingSenders += claude.sender
        open(loaded = native.records)
        settle()
        assertEquals(emptyList<String>(), working.map { it.rowId })
        composeRule.runOnIdle {
            native.put(later.copy(deleted = true))
            load(native.records)
        }
        await { working.map { it.rowId } == listOf(left.messageIdHex) }
    }

    /**
     * MDK fails to look the deleted later turn up by its ID, with the error it also gives for a row that is gone. Its
     * second still has it, so the turn before it runs.
     */
    @Test
    fun aFailedLookupDoesNotReadAsAPrunedRow() {
        deleteLater { it.sender == null && it.since == null }
        assertWorks(left)
    }

    /** That read fails too, so the agent is read again without anything new, and until then a Stop does not leave. */
    @Test
    fun aReadThatCannotTellIsRepeated() {
        deleteLater { it.sender == null }
        sendStop(left)
        assertStopped()
        native.failingWhen = { false }
        await { working.map { it.rowId } == listOf(left.messageIdHex) }
        assertWorks(left)
    }

    /**
     * The turn's deadline passes while a Stop asks MDK whether the deleted turn that took its place is still stored. It
     * is, so the turn counts again, but it has expired by then.
     */
    @Test
    fun aTurnThatExpiresDuringTheLastLookIsNotStopped() {
        native.records = sessions + left + later.copy(deleted = true)
        openAndRead(loaded = sessions)
        val expiry = System.currentTimeMillis() / 1_000 + EXPIRY_SECONDS
        change { native.put(left.copy(retentionExpiresAt = expiry.toULong())) }
        assertEquals(listOf(left.messageIdHex), working.map { it.rowId })

        val turns = listOf(left, later).mapNotNull(controller.agentTimeline::itemFor)
        assertEquals(2, turns.size)
        val over = controller.agentTimeline.sessionReads.over
        over.learn(turns)
        var askedAt = Long.MAX_VALUE
        native.failingWhen = { query ->
            if (query.sender == null && query.beforeMessageId == later.messageIdHex) {
                askedAt = minOf(askedAt, System.currentTimeMillis() / 1_000)
                waitPast(expiry)
            }
            false
        }
        sendStop(left)
        assertTrue("asked while the turn ran", askedAt < expiry)
        assertStopped()
    }

    /**
     * While Claude's reads fail, the activity log shows the turn left open and the later one, and the latest page all
     * but the rows [offLatestPage]. The details of the turn left open offer no Stop.
     */
    private fun assertOverFromTheLog(
        offLatestPage: Set<String>,
        loaded: List<TimelineMessageRecordFfi> = sessions,
    ) {
        native.records = sessions + left + later
        native.offPage = offLatestPage
        native.failingSenders += claude.sender
        open(loaded = loaded)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { pagesOpened == 1 }
        settle()
        native.offPage = emptySet()
        // A thread's page is the log's, limited to the thread's own rows.
        composeRule.runOnIdle { activity.showThread("thread") }
        await { pagesOpened == 2 }
        settle()

        val turn = checkNotNull(controller.agentTimeline.itemFor(left))
        composeRule.runOnIdle { activity.show(claude.sender, turn) }
        settle()
        assertEquals("the latest page did not open anew", 2, pagesOpened)
        assertEquals(emptyList<String>(), working.map { it.rowId })
        assertEquals(0, composeRule.onAllNodesWithText("Working ·", substring = true).fetchSemanticsNodes().size)
        assertEquals(0, stops(claude))
    }

    /** Opens the chat on a replaced turn and deletes the later one, while MDK answers no read that [fails] names. */
    private fun deleteLater(fails: (TimelineMessageQueryFfi) -> Boolean) {
        native.records = sessions + left + later
        openAndRead(loaded = sessions + left)
        native.failingWhen = { query -> if (fails(query)) throw MarmotKitException.Runtime("busy") else false }
        change {
            // The chat sees another update while MDK's reads are its only evidence of the deletion.
            native.records = native.records.map { if (it == later) it.copy(deleted = true) else it }
            native.put(claude.session("new", 1, version = 2))
        }
    }

    /**
     * Opens the whole history while Claude's reads fail. [ended] has expired and is gone once they work again, and the
     * turn after it is the running one.
     */
    private fun assertWorksOnceGone(ended: TimelineMessageRecordFfi) {
        val running = native.records.last()
        native.failingSenders += claude.sender
        open(loaded = native.records - running)
        composeRule.runOnIdle { activity.show(claude.sender) }
        await { pagesOpened == 1 }
        settle()
        composeRule.runOnIdle { putOnPage(ended.copy(retentionExpiresAt = 5uL)) }
        settle()
        composeRule.runOnIdle {
            takeFromChat(ended)
            load(native.records)
        }
        settle()
        recoverReads(claude)
        assertWorks(running)
    }

    /** Opens the chat with [loaded] and waits for its first read, by which Claude does nothing. */
    private fun openAndRead(loaded: List<TimelineMessageRecordFfi>) {
        open(loaded = loaded)
        await { activity.sessions?.read(claude.sender) != null }
        settle()
    }

    /** Runs [action] on the chat and lets the read that follows end. */
    private fun change(action: () -> Unit) {
        val before = native.queries.size
        composeRule.runOnIdle(action)
        await { native.queries.size > before }
        settle()
    }

    /** Nothing shows [turn] as work, neither in the composer nor in the details, and a Stop for it does not leave. */
    private fun assertOver(turn: TimelineMessageRecordFfi) {
        assertEquals(emptyList<String>(), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(0, stops(claude))
        sendStop(turn)
        assertStopped()
    }

    /** Every surface shows [turn] as work, and a Stop for it leaves. */
    private fun assertWorks(turn: TimelineMessageRecordFfi) {
        assertEquals(listOf(turn.messageIdHex), working.map { it.rowId })
        composeRule.runOnIdle { activity.show(claude.sender) }
        settle()
        assertEquals(1, stops(claude))
        sendStop(turn)
        assertStopped(turn)
    }

    /** Sends the Stop that a surface would have offered for [turn], and waits until it was accepted or refused. */
    private fun sendStop(turn: TimelineMessageRecordFfi) {
        val item = checkNotNull(controller.agentTimeline.itemFor(turn))
        val sent =
            CoroutineScope(Dispatchers.Main).async {
                controller.sendAgentRequest(item, AgentRequest.Interrupt(words = "Stop"), "token")
            }
        await { sent.isCompleted }
    }

    private companion object {
        const val EXPIRY_SECONDS = 8L
    }
}
