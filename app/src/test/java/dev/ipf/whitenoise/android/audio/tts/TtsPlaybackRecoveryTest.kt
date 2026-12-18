package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class TtsPlaybackRecoveryTest {
    @Test
    fun laterPrebufferFailureRetainsTheEarliestUnfinishedSentenceAndRejectsOldCallbacks() {
        val harness = TtsQueueHarness()
        val queue = harness.queue
        queue.start(listOf(mappedMessage("m1", "Alice", "First. Second.")))
        val first = harness.utteranceId(0)
        val later = harness.utteranceId(1)

        queue.onError(later, TextToSpeech.ERROR_NETWORK)

        val paused = queue.state.value as TtsState.Paused
        assertEquals(0, paused.chunkIndex)
        assertEquals(TtsError.Network, paused.error)
        assertEquals(TtsPassage("m1", 0), paused.passage)
        assertEquals(listOf("m1"), queue.queuedMessagesSnapshot().map { it.messageIdHex })
        queue.onDone(first)
        queue.onError(first, TextToSpeech.ERROR_SYNTHESIS)
        assertEquals(paused, queue.state.value)
        assertEquals(0, harness.terminalCalls)

        queue.resume()
        assertTrue(queue.state.value is TtsState.Speaking)
        assertEquals(paused.sessionId, queue.state.value.sessionId)
        assertEquals(listOf("Alice: First.", "Second."), harness.lastSpokenTexts(2))
        assertNotEquals(first, harness.utteranceId(2))
        queue.onDone(later)
        assertEquals(0, queue.state.value.chunkIndex)
        queue.onDone(harness.utteranceId(2))
        queue.onDone(harness.utteranceId(3))
        assertTrue(queue.state.value is TtsState.Idle)
        assertEquals(1, harness.terminalCalls)
    }

    /** Appending during error recovery preserves both the paused error and the frozen visible word highlight. */
    @Test
    fun arrivalsAfterFailureStayQueuedPreserveFrozenHighlightAndOnlySpeakOnExplicitResume() {
        val harness = TtsQueueHarness()
        val queue = harness.queue
        queue.start(listOf(mappedMessage("m1", "Alice", "First.")))
        // "Alice: First." -> body word "First" starts after the 7-character sender prefix.
        queue.onRangeStart(harness.utteranceId(0), 7, 12, 0)
        val frozenWord = queue.state.value.passage
        assertTrue(frozenWord?.visibleWord?.isNotEmpty() == true)

        queue.onError(harness.utteranceId(0), TextToSpeech.ERROR_SYNTHESIS)
        assertEquals(frozenWord, queue.state.value.passage)

        assertTrue(queue.append(listOf(mappedMessage("m2", "Bob", "Second."))))
        assertEquals(1, harness.enqueued.size)
        val paused = queue.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(frozenWord, paused.passage)
        queue.resume()
        assertEquals(listOf("Alice: First.", "Bob: Second."), harness.lastSpokenTexts(2))
    }

    @Test
    fun repeatedImmediateFailureRemainsRetryableAndStopRevokesIt() {
        val harness = TtsQueueHarness(enqueueResult = TextToSpeech.ERROR)
        val queue = harness.queue
        queue.start(listOf(ttsMessageWithId("m1", "alice", "Alice", "First.")))
        val session = queue.state.value.sessionId
        repeat(3) {
            queue.resume()
            assertTrue(queue.state.value is TtsState.Paused)
            assertEquals(session, queue.state.value.sessionId)
            assertEquals(1, queue.queuedMessagesSnapshot().size)
        }
        queue.stop()
        val idle = queue.state.value
        harness.enqueueResult = TextToSpeech.SUCCESS
        queue.resume()
        queue.onError(harness.utteranceId(0), TextToSpeech.ERROR_NETWORK)
        assertEquals(idle, queue.state.value)
        assertTrue(queue.queuedMessagesSnapshot().isEmpty())
    }

    @Test
    fun stopCallbacksDeliveredSynchronouslyCannotFinishTheInterruptedQueue() {
        var stoppedUtterance: String? = null
        lateinit var queue: TtsPlaybackQueue
        queue =
            TtsPlaybackQueue(
                stopEngine = {
                    stoppedUtterance?.let {
                        queue.onStopped(it, interrupted = true)
                        queue.onDone(it)
                    }
                },
                enqueue = { _, id ->
                    stoppedUtterance = id
                    TextToSpeech.SUCCESS
                },
            )
        queue.start(listOf(ttsMessage("alice", "Alice", "First.")))
        queue.onError(stoppedUtterance, TextToSpeech.ERROR_SYNTHESIS)
        assertTrue(queue.state.value is TtsState.Paused)
        assertEquals(1, queue.queuedMessagesSnapshot().size)
    }

    /** Paused navigation across sentences, messages, and seeks clears any stale paused error. */
    @Test
    fun pausedNavigationClearsStalePausedError() {
        val harness = TtsQueueHarness()
        val queue = harness.queue
        val m1 = mappedMessage("m1", "Alice", "First. Second.")
        val m2 = mappedMessage("m2", "Bob", "Third.")
        queue.start(listOf(m1, m2))

        queue.onError(harness.utteranceId(0), TextToSpeech.ERROR_NETWORK)
        assertEquals(TtsError.Network, (queue.state.value as TtsState.Paused).error)
        assertEquals(TtsPassage("m1", 0), queue.state.value.passage)

        assertEquals(TtsNavigationOutcome.Moved, queue.skipNextSentence())
        val afterNext = queue.state.value as TtsState.Paused
        assertNull(afterNext.error)
        assertEquals(1, afterNext.sentenceIndexWithinMessage)

        queue.reportPausedError(TtsError.AudioFocusDenied)
        assertEquals(TtsError.AudioFocusDenied, (queue.state.value as TtsState.Paused).error)
        assertEquals(TtsNavigationOutcome.Moved, queue.skipPreviousSentence())
        assertNull((queue.state.value as TtsState.Paused).error)

        queue.reportPausedError(TtsError.Synthesis)
        assertEquals(TtsSeekResult.RepositionedAcrossMessages, queue.seekTo("m2", 0))
        val afterSeek = queue.state.value as TtsState.Paused
        assertNull(afterSeek.error)
        assertEquals(1, afterSeek.messageIndex)
    }

    /** Unexpected engine onStop pauses recoverably, freezing the mapped body word without stranding Speaking. */
    @Test
    fun unexpectedEngineOnStopPausesRecoverablyWithoutStrandingOrCompleting() {
        var interrupted = 0
        var stops = 0
        val enqueued = mutableListOf<Pair<TtsChunk, String>>()
        val queue =
            TtsPlaybackQueue(
                stopEngine = { stops += 1 },
                enqueue = { chunk, id ->
                    enqueued += chunk to id
                    TextToSpeech.SUCCESS
                },
                onInterrupted = { interrupted += 1 },
            )
        queue.start(listOf(mappedMessage("m1", "Alice", "First. Second.")))
        val firstId = enqueued[0].second
        // "Alice: First." -> body word "First" spans [7, 12) after the sender prefix.
        queue.onRangeStart(firstId, 7, 12, 0)
        val frozen = queue.state.value.passage
        assertTrue(frozen?.visibleWord?.isNotEmpty() == true)

        queue.onStopped(firstId, interrupted = true)

        val paused = queue.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(0, paused.chunkIndex)
        assertEquals(frozen, paused.passage)
        assertEquals(1, interrupted)
        assertEquals(2, stops)

        // Stale onStopped after resume is ignored and cannot interrupt the new generation.
        queue.resume()
        assertTrue(queue.state.value is TtsState.Speaking)
        queue.onStopped(firstId, interrupted = true)
        assertTrue(queue.state.value is TtsState.Speaking)
        assertEquals(1, interrupted)
    }

    private fun mappedMessage(
        id: String,
        sender: String,
        text: String,
    ): TtsQueuedMessage {
        val chunks = TtsChunker.chunk(text, Locale.US, maxChunkLength = 4_000)
        return TtsQueuedMessage(
            senderKey = sender.lowercase(Locale.US),
            senderDisplayName = sender,
            preview = text,
            messageIdHex = id,
            chunks =
                chunks.map { chunk ->
                    chunk.copy(
                        messageIdHex = id,
                        visibleSpans =
                            listOf(
                                TtsSpokenTextSpan(
                                    spoken = TtsTextRange(0, chunk.text.length),
                                    visible = TtsVisibleTextSpan("plain", chunk.sourceStart, chunk.sourceEnd),
                                ),
                            ),
                    )
                },
        )
    }
}
