package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsPlaybackQueueProgressTest {
    private val TtsQueueHarness.speakingProgress: Float get() = speakingState.messageProgressFraction

    @Test
    fun multiSentenceMessageStartsBelowFirstSentenceCompletion() {
        val harness =
            startedQueue(aliceMessage("Sentence one is long.", "Sentence two.", "Sentence three.", "Sentence four."))

        val state = harness.speakingState
        assertEquals(0, state.sentenceIndexWithinMessage)
        assertEquals(4, state.sentenceCountWithinMessage)
        assertTrue(
            "Progress must stay within the first sentence, not near completion",
            state.messageProgressFraction < 0.25f,
        )
    }

    @Test
    fun rangeCallbackAdvancesProgressWithinTheActiveMessage() {
        val harness = startedQueue(anonymousMessage("Alpha beta.", "Gamma delta."))

        harness.rangeHalf()

        val progress = harness.speakingProgress
        assertTrue(progress > 0.1f)
        assertTrue(progress < 0.5f)
    }

    @Test
    fun senderPrefixDoesNotInflateMessageProgress() {
        val harness = startedQueue(aliceMessage("Hello world."))

        val prefixLength = "Alice: ".length
        harness.range(start = prefixLength + 6, end = harness.spokenTextLength())

        assertEquals(0.5f, harness.speakingProgress, 0.01f)
    }

    @Test
    fun progressResetsWhenMovingToTheNextMessage() {
        val harness = startedQueue(aliceMessage("First."), bobMessage("Second."))
        harness.complete(0)

        val state = harness.speakingState
        assertEquals(1, state.messageIndex)
        assertEquals(0f, state.messageProgressFraction, 0.001f)
    }

    @Test
    fun rangeCallbackAdvancesAfterAnAutomaticMessageTransition() {
        val harness = startedQueue(anonymousMessage("First."), anonymousMessage("Second message."))
        harness.complete(0)

        harness.rangeHalf(position = 1)

        val state = harness.speakingState
        assertEquals(1, state.messageIndex)
        assertTrue(state.messageProgressFraction > 0f)
    }

    @Test
    fun pauseFreezesProgressAndResumeDoesNotMoveBackward() {
        val harness = startedQueue(anonymousMessage("One two three four."))
        val utteranceId = harness.utteranceId(0)
        val spokenLength = harness.spokenTextLength()
        harness.rangeHalf()
        val pausedAt = harness.speakingProgress

        harness.queue.pause()
        harness.queue.onRangeStart(utteranceId, start = 0, end = spokenLength)
        assertEquals(pausedAt, harness.pausedState.messageProgressFraction, 0.001f)

        harness.queue.resume()
        assertTrue(harness.speakingProgress >= pausedAt - 0.001f)
    }

    @Test
    fun appendedAutoReadDoesNotChangeTheCurrentMessageDenominator() {
        val harness = startedQueue(anonymousMessage("Alpha.", "Beta."))
        harness.rangeHalf()
        val beforeAppend = harness.speakingProgress

        harness.queue.append(listOf(anonymousMessage("Later.")))
        assertEquals(beforeAppend, harness.speakingProgress, 0.001f)
    }

    @Test
    fun staleRangeCallbacksAreIgnored() {
        val harness = startedQueue(anonymousMessage("One.", "Two."))
        val staleId = harness.utteranceId(0)
        harness.complete(0)

        harness.queue.onRangeStart(staleId, start = 0, end = 3)
        val state = harness.speakingState
        assertEquals(1, state.sentenceIndexWithinMessage)
        assertEquals(0.5f, state.messageProgressFraction, 0.001f)
    }

    @Test
    fun splitSentenceProgressDoesNotRegressAtAChunkBoundary() {
        val harness =
            startedQueue(
                ttsMessageWithChunks(
                    senderKey = "",
                    senderDisplayName = "",
                    preview = "One long sentence.",
                    chunks = listOf("Long first part" to 0, "and its second part." to 0),
                ),
            )
        val firstLength = harness.spokenTextLength(0)
        harness.range(start = firstLength - 1, end = firstLength, position = 0)
        val beforeBoundary = harness.speakingProgress

        harness.complete(0)

        assertEquals(0, harness.speakingState.sentenceIndexWithinMessage)
        assertTrue(harness.speakingProgress >= beforeBoundary)
    }

    @Test
    fun previousSentenceDoesNotRegressProgressWithinTheMessage() {
        val harness = startedQueue(anonymousMessage("First.", "Second."))
        harness.complete(0)
        val beforeNavigation = harness.speakingProgress

        harness.queue.skipPreviousSentence()

        assertTrue(harness.speakingProgress >= beforeNavigation)
    }

    @Test
    fun replacingTheCurrentSlotWithAnotherMessageResetsProgress() {
        val harness = startedQueue(anonymousMessage("Old message.", id = "old"))
        val staleUtterance = harness.utteranceId(0)
        harness.range(start = 4, end = harness.spokenTextLength())
        assertTrue(harness.speakingProgress > 0f)

        harness.replaceWith("new", TtsWindowSentenceTarget.First, anonymousMessage("New message.", id = "new"))

        assertEquals(0f, harness.speakingProgress, 0.001f)
        harness.queue.onRangeStart(staleUtterance, start = 8, end = harness.spokenTextLength())
        assertEquals(0f, harness.speakingProgress, 0.001f)
    }

    @Test
    fun editingTheCurrentMessageResetsProgress() {
        val harness = startedQueue(anonymousMessage("Original text.", id = "same"))
        harness.range(start = 4, end = harness.spokenTextLength())
        assertTrue(harness.speakingProgress > 0f)

        harness.replaceWith("same", TtsWindowSentenceTarget.First, anonymousMessage("Edited text.", id = "same"))

        assertEquals(0f, harness.speakingProgress, 0.001f)
    }

    @Test
    fun malformedRangeFallsBackToSentenceProgress() {
        val harness = startedQueue(anonymousMessage("One.", "Two.", "Three."))
        val spokenLength = harness.spokenTextLength()

        harness.range(start = spokenLength, end = spokenLength - 1)

        assertEquals(0f, harness.speakingProgress, 0.001f)
    }

    @Test
    fun outOfBoundsRangeFallsBackToSentenceProgress() {
        val harness = startedQueue(anonymousMessage("One.", "Two."))

        harness.range(start = 0, end = harness.spokenTextLength() + 1)

        assertEquals(0f, harness.speakingProgress, 0.001f)
    }

    @Test
    fun nonMonotonicRangeKeepsTheHighestObservedProgress() {
        val harness = startedQueue(anonymousMessage("Alpha beta gamma delta."))
        val spokenLength = harness.spokenTextLength()
        harness.rangeHalf()
        val midProgress = harness.speakingProgress

        harness.range(start = 0, end = spokenLength / 4)

        assertEquals(midProgress, harness.speakingProgress, 0.001f)
    }

    @Test
    fun errorKeepsTheHighestObservedProgress() {
        val harness = startedQueue(anonymousMessage("Alpha beta gamma delta."))
        harness.rangeHalf()
        val progressBeforeError = harness.speakingProgress

        harness.queue.onError(harness.utteranceId(0), TextToSpeech.ERROR_SYNTHESIS)

        assertEquals(progressBeforeError, harness.pausedState.messageProgressFraction, 0.001f)
    }

    @Test
    fun speechRateBoundaryRequeueDoesNotRegressProgress() {
        val harness = startedQueue(anonymousMessage("First sentence.", "Second sentence."))
        val staleNextUtterance = harness.utteranceId(1)
        val firstLength = harness.spokenTextLength(0)
        harness.range(start = firstLength - 1, end = firstLength, position = 0)
        val beforeRequeue = harness.speakingProgress

        harness.queue.refreshPendingChunksAtNextBoundary()
        harness.complete(0)

        val afterRequeue = harness.speakingProgress
        assertTrue(afterRequeue >= beforeRequeue)
        harness.queue.onRangeStart(staleNextUtterance, start = 0, end = harness.spokenTextLength(1))
        assertEquals(afterRequeue, harness.speakingProgress, 0.001f)
    }

    @Test
    fun oneChunkNoRangeCompletionPublishesTerminalIdleProgress() {
        val harness = startedQueue(anonymousMessage("Hello."))

        harness.complete(0)

        val idle = harness.state as TtsState.Idle
        assertEquals(1f, idle.messageProgressFraction, 0.001f)
        assertEquals(1, idle.messageCount)
    }

    @Test
    fun sameSlotSamePreviewReplacementIncrementsProgressGeneration() {
        val sharedPreview = "A".repeat(120)
        val harness = startedQueue(anonymousMessage("Original tail.", id = "same").copy(preview = sharedPreview))
        val before = harness.speakingState.messageProgressGeneration
        harness.range(start = 4, end = harness.spokenTextLength())
        assertTrue(harness.speakingProgress > 0f)

        harness.replaceWith(
            "same",
            TtsWindowSentenceTarget.First,
            anonymousMessage("Replacement tail.", id = "same").copy(preview = sharedPreview),
        )

        assertTrue(harness.speakingState.messageProgressGeneration > before)
        assertEquals(0f, harness.speakingProgress, 0.001f)
    }

    @Test
    fun requeueInvalidatesRangeCallbacksFromThePreviousGeneration() {
        val harness = startedQueue(anonymousMessage("One.", "Two."))
        val staleId = harness.utteranceId(0)
        harness.queue.skipNextSentence()

        harness.queue.onRangeStart(staleId, start = 0, end = harness.spokenTextLength(harness.enqueued.lastIndex))

        assertEquals(0.5f, harness.speakingProgress, 0.001f)
    }
}
