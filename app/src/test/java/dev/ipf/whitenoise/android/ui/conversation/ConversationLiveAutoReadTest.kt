package dev.ipf.whitenoise.android.ui.conversation

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.TimelineMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLiveAutoReadTest {
    private val opened = listOf(message("a", 1uL), message("b", 2uL))
    private val arrived = opened + message("c", 3uL)
    private val speaking =
        TtsState.Speaking(
            chunkIndex = 0,
            chunkCount = 1,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = 0,
            sentenceCountWithinMessage = 1,
            messagePreview = "",
        )
    private val drained = TtsState.Idle(messageCount = 1, messageProgressFraction = 1f)
    private val stopped = TtsState.Idle()

    @Test
    fun idleVisibleChatSpeaksOnlyRowsAfterTheOpenTail() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(opened))
        assertEquals(listOf("c"), cursor.ids(arrived))
        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun otherSpeechOrAHiddenScreenHoldsArrivalsUntilTheyCanBeSpoken() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(arrived, playback = ConversationLivePlayback.Busy))
        assertEquals(emptyList<String>(), cursor.ids(arrived + message("d", 4uL), visible = false))
        assertEquals(listOf("c", "d"), cursor.ids(arrived + message("d", 4uL)))
    }

    @Test
    fun anOwnedQueueLeavesArrivalsToTheContinuation() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(arrived, playback = ConversationLivePlayback.OwnedQueue))
        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun anOwnedQueueAdvancesEvenWhileHidden() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(
            emptyList<String>(),
            cursor.ids(arrived, visible = false, playback = ConversationLivePlayback.OwnedQueue),
        )
        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun disabledAutoReadMovesPastArrivalsInsteadOfReplayingThemLater() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(arrived, enabled = false))
        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun aWindowDetachedFromTheLiveTailNeverSpeaksPagedRows() {
        val cursor = ConversationLiveAutoReadCursor(opened)
        val history = listOf(message("old", 0uL), message("a", 1uL))
        val backAtTail = arrived + message("d", 4uL)

        assertEquals(emptyList<String>(), cursor.ids(history, attached = false))
        // The first observation back at the tail only re-anchors the cursor.
        assertEquals(emptyList<String>(), cursor.ids(backAtTail))
        assertEquals(listOf("e"), cursor.ids(backAtTail + message("e", 5uL)))
    }

    @Test
    fun olderHistoryLoadedAboveTheTailIsNotAnArrival() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(listOf(message("old", 0uL)) + opened))
    }

    @Test
    fun aWindowThatEmptiesWhileReloadingDoesNotReplayItsHistory() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        assertEquals(emptyList<String>(), cursor.ids(emptyList()))
        assertEquals(listOf("c"), cursor.ids(arrived))
    }

    @Test
    fun aConversationOpenedEmptySpeaksItsFirstMessage() {
        val cursor = ConversationLiveAutoReadCursor(emptyList())

        assertEquals(listOf("a"), cursor.ids(listOf(message("a", 1uL))))
    }

    @Test
    fun aFinishedQueueKeepsTheLaneArmed() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        cursor.observePlayback(speaking, visible = true)
        cursor.observePlayback(drained, visible = true)

        assertFalse(cursor.stopped)
        assertEquals(listOf("c"), cursor.ids(arrived))
    }

    @Test
    fun stoppingVisibleSpeechKeepsTheLaneQuietUntilReopened() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        cursor.observePlayback(speaking, visible = true)
        cursor.observePlayback(stopped, visible = true)

        assertTrue(cursor.stopped)
        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun aStopWhileHiddenOrLockedDoesNotSilenceTheLane() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        cursor.observePlayback(speaking, visible = true)
        cursor.observePlayback(stopped, visible = false)

        assertFalse(cursor.stopped)
        assertEquals(listOf("c"), cursor.ids(arrived))
    }

    @Test
    fun anIdleStateWithoutAudibleSpeechIsNotAStop() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        cursor.observePlayback(TtsState.Preparing(stopped), visible = true)
        cursor.observePlayback(stopped, visible = true)

        assertFalse(cursor.stopped)
    }

    @Test
    fun aRefusedStartKeepsTheLaneQuiet() {
        val cursor = ConversationLiveAutoReadCursor(opened)

        cursor.stop()

        assertEquals(emptyList<String>(), cursor.ids(arrived))
    }

    @Test
    fun onlyIdlePlaybackMayStartAQueue() {
        assertEquals(ConversationLivePlayback.Idle, conversationLivePlayback(drained, ownsAutoReadSession = true))
        assertEquals(
            ConversationLivePlayback.OwnedQueue,
            conversationLivePlayback(speaking, ownsAutoReadSession = true),
        )
        assertEquals(ConversationLivePlayback.Busy, conversationLivePlayback(speaking, ownsAutoReadSession = false))
        assertEquals(
            ConversationLivePlayback.Busy,
            conversationLivePlayback(TtsState.Preparing(stopped), ownsAutoReadSession = true),
        )
    }

    private fun ConversationLiveAutoReadCursor.ids(
        timeline: List<TimelineMessage>,
        attached: Boolean = true,
        visible: Boolean = true,
        enabled: Boolean = true,
        playback: ConversationLivePlayback = ConversationLivePlayback.Idle,
    ): List<String> = arrivals(timeline, attached, visible, enabled, playback).map { it.record.messageIdHex }

    /** Builds a received message with the given id and timeline order. */
    private fun message(
        id: String,
        timelineOrder: ULong,
    ): TimelineMessage =
        TimelineMessage(
            id = "msg:$id",
            record =
                AppMessageRecordFfi(
                    invalidated = false,
                    messageIdHex = id,
                    direction = "received",
                    groupIdHex = "group",
                    sender = "alice",
                    plaintext = "text-$id",
                    contentTokens =
                        MarkdownDocumentFfi(
                            truncated = false,
                            blocks = emptyList(),
                            blankLinesBefore = ByteArray(0),
                        ),
                    kind = 9uL,
                    tags = emptyList(),
                    sourceEpoch = null,
                    retentionSeconds = null,
                    retentionExpiresAt = null,
                    recordedAt = timelineOrder,
                    receivedAt = timelineOrder,
                    sticker = null,
                ),
            status = MessageStatus.Received,
            timelineOrder = timelineOrder,
        )
}
