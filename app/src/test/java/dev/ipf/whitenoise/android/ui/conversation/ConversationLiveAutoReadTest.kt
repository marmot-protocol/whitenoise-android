package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The live lane owns only the *start* of an idle session, so its cursor has to prove
 * the failures reported for the open-time lane: a drained conversation keeps listening,
 * a filtered arrival never consumes the listener, a hidden screen replays nothing, and
 * speaking/paused/preparing queues are never replaced.
 */
class ConversationLiveAutoReadTest {
    private fun row(id: String, order: ULong): TimelineMessage = projectedTimelineMessage(timelineAppMessage(id, order))

    private fun speaking(sessionId: Long = 1L) =
        TtsState.Speaking(
            sessionId = sessionId,
            chunkIndex = 0,
            chunkCount = 1,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = 0,
            sentenceCountWithinMessage = 1,
            messagePreview = "preview",
        )

    private fun completed(sessionId: Long = 1L) =
        TtsState.Idle(
            sessionId = sessionId,
            chunkIndex = 1,
            chunkCount = 1,
            messageIndex = 1,
            messageCount = 1,
            messageProgressFraction = 1f,
        )

    private fun ConversationLiveAutoReadCursor.incoming(
        rows: List<TimelineMessage>,
        state: TtsState = TtsState.Idle(),
        eligible: Boolean = true,
    ): List<String> =
        arrivals(rows, state, eligible) { it.record.direction == "sent" }.map { it.record.messageIdHex }

    @Test
    fun drainedOpenConversationStillSpeaksTheNextIncomingRow() {
        val history = listOf(row("history", 1uL))
        val cursor = ConversationLiveAutoReadCursor(history, TtsState.Idle())
        val first = history + row("first", 2uL)

        assertEquals(listOf("first"), cursor.incoming(first))
        assertEquals(emptyList<String>(), cursor.incoming(first, speaking()))
        // The queue drains into a completed Idle: the lane must stay armed.
        assertEquals(emptyList<String>(), cursor.incoming(first, completed()))
        assertEquals(listOf("second"), cursor.incoming(first + row("second", 3uL), completed()))
    }

    @Test
    fun manualStopIsNotUndoneUntilTheScreenIsReentered() {
        val cursor = ConversationLiveAutoReadCursor(emptyList(), TtsState.Idle())
        val rows = listOf(row("one", 1uL))

        assertEquals(listOf("one"), cursor.incoming(rows))
        assertEquals(emptyList<String>(), cursor.incoming(rows, speaking()))
        // Stop empties the queue, so its Idle carries no completed message and no progress.
        assertEquals(emptyList<String>(), cursor.incoming(rows, TtsState.Idle(sessionId = 1)))
        assertEquals(emptyList<String>(), cursor.incoming(rows + row("two", 2uL), TtsState.Idle(sessionId = 1)))
        // Leaving and reopening the screen is a new lane with a fresh cursor.
        val reopened = ConversationLiveAutoReadCursor(rows, TtsState.Idle(sessionId = 1, messageProgressFraction = 1f))
        assertEquals(listOf("two"), reopened.incoming(rows + row("two", 2uL), TtsState.Idle(sessionId = 1)))
    }

    @Test
    fun aRefusedPreparationDoesNotSilenceTheLane() {
        val cursor = ConversationLiveAutoReadCursor(emptyList(), TtsState.Idle())
        val rows = listOf(row("one", 1uL))

        assertEquals(listOf("one"), cursor.incoming(rows))
        // A preparation that never spoke (denied consent, unsupported language) clears back
        // to an empty Idle; that is not a manual Stop.
        assertEquals(emptyList<String>(), cursor.incoming(rows, TtsState.Preparing(TtsState.Idle(sessionId = 2))))
        assertEquals(emptyList<String>(), cursor.incoming(rows, TtsState.Idle(sessionId = 2)))
        assertEquals(listOf("two"), cursor.incoming(rows + row("two", 2uL), TtsState.Idle(sessionId = 2)))
    }

    @Test
    fun unspeakableArrivalDoesNotDisarmLaterSpeech() {
        val cursor = ConversationLiveAutoReadCursor(emptyList(), TtsState.Idle())
        val own = row("own", 1uL).let { it.copy(record = it.record.copy(direction = "sent")) }
        val deleted = row("deleted", 2uL).let { it.copy(projected = it.projected?.copy(deleted = true)) }

        assertEquals(emptyList<String>(), cursor.incoming(listOf(own, deleted)))
        assertEquals(listOf("incoming"), cursor.incoming(listOf(own, deleted, row("incoming", 3uL))))
    }

    @Test
    fun speakingPausedOrPreparingQueuesAreNeverReplaced() {
        val history = listOf(row("seen", 1uL))
        val arriving = history + row("arriving", 2uL)
        val cursor = ConversationLiveAutoReadCursor(history, TtsState.Idle())

        // A row arriving mid-session belongs to that session or to manual speech; this lane
        // must neither replace the queue nor repeat the row afterwards.
        assertEquals(emptyList<String>(), cursor.incoming(arriving, TtsState.Preparing(TtsState.Idle(sessionId = 1))))
        assertEquals(emptyList<String>(), cursor.incoming(arriving, completed(sessionId = 1)))
        assertEquals(listOf("later"), cursor.incoming(arriving + row("later", 3uL), completed(sessionId = 1)))
    }

    @Test
    fun hiddenArrivalsAreNotReplayedWhenTheScreenReturns() {
        val cursor = ConversationLiveAutoReadCursor(emptyList(), TtsState.Idle())
        val hidden = listOf(row("hidden", 1uL))

        assertEquals(emptyList<String>(), cursor.incoming(hidden, eligible = false))
        assertEquals(emptyList<String>(), cursor.incoming(hidden))
        assertEquals(listOf("visible"), cursor.incoming(hidden + row("visible", 2uL)))
    }

    @Test
    fun pagingIntoHistoryCannotLowerTheLiveWatermark() {
        val cursor = ConversationLiveAutoReadCursor(listOf(row("tail", 10uL)), TtsState.Idle())

        assertEquals(emptyList<String>(), cursor.incoming(listOf(row("older", 2uL))))
        assertEquals(emptyList<String>(), cursor.incoming(listOf(row("old", 5uL), row("tail", 10uL))))
        assertEquals(listOf("new"), cursor.incoming(listOf(row("old", 5uL), row("tail", 10uL), row("new", 11uL))))
    }

    @Test
    fun aRowTrimmedBeforeCommitAbandonsTheWholeStart() {
        val cursor = ConversationLiveAutoReadCursor(emptyList(), TtsState.Idle())
        val rows = listOf(row("one", 1uL), row("two", 2uL))

        assertEquals(rows, cursor.stillIncoming(rows, rows) { false })
        assertNull(cursor.stillIncoming(rows.dropLast(1), rows) { false })
        val deleted = rows.map { it.copy(projected = it.projected?.copy(deleted = true)) }
        assertEquals(emptyList<TimelineMessage>(), cursor.stillIncoming(rows, deleted) { false })
    }

    @Test
    fun anOpenBacklogStillCountsAsTheFirstStart() {
        val history = listOf(row("unread", 1uL))
        val cursor = ConversationLiveAutoReadCursor(history, TtsState.Idle())
        assertFalse(cursor.observedActivity)
        assertTrue(
            cursor
                .arrivals(history + row("live", 2uL), TtsState.Preparing(TtsState.Idle()), eligible = false) { false }
                .isEmpty(),
        )
        assertTrue(cursor.observedActivity)
        assertEquals(emptyList<String>(), cursor.incoming(history + row("live", 2uL)))
    }
}
