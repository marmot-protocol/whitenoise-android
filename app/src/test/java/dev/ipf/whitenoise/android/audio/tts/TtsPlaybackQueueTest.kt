package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsPlaybackQueueTest {
    private val TtsQueueHarness.passage: TtsPassage? get() = state.passage
    private val TtsQueueHarness.hasVisibleWord: Boolean get() = passage?.visibleWord?.isNotEmpty() == true

    /** Forced previous/next navigation never treats a document filename or its sender as spoken content. */
    @Test
    fun attachmentNavigationIsBodyFirstWhileMessageSendersRemainSpoken() {
        val document =
            aliceMessage("First sentence.", "Second sentence.", id = "attachment:m1:0")
                .copy(attachmentDisplayName = "notes.txt")
        val harness = startedQueue(document, bobMessage("A message.", id = "m2"))
        assertEquals(listOf("First sentence.", "Second sentence."), harness.enqueued.take(2).map { it.first.text })
        harness.queue.skipNextMessage()
        assertEquals("Bob: A message.", harness.lastSpokenText)
        val previousStart = harness.enqueued.size
        harness.queue.skipPreviousMessage()
        assertEquals(
            listOf("First sentence.", "Second sentence."),
            harness.enqueued
                .drop(previousStart)
                .take(2)
                .map { it.first.text },
        )
        val sentenceStart = harness.enqueued.size
        harness.queue.skipNextSentence()
        val submitted = harness.enqueued[sentenceStart].first
        assertEquals("Second sentence.", submitted.text)
        assertNull(submitted.senderPrefix)
        assertEquals(0, harness.state.messageIndex)
        assertEquals(1, harness.state.sentenceIndexWithinMessage)
    }

    /** A document is not a spoken sender introduction, including before a message from the same person. */
    @Test
    fun messageAfterAttachmentStillAnnouncesItsActualSender() {
        val document = aliceMessage("Document body.").copy(attachmentDisplayName = "notes.txt")
        val harness = startedQueue(document, aliceMessage("A message."))
        assertEquals(listOf("Document body.", "Alice: A message."), harness.lastSpokenTexts(2))
    }

    /** Remaining seconds fall as the active message advances and halve when the rate doubles. */
    @Test
    fun remainingTimeEstimateTracksTheActiveMessageProgressAndRate() {
        val message = mappedMessage(text = "Hello world.")
        val harness = startedQueue(message)
        val units = message.chunks.sumOf { TtsWordTimingEstimate.weightedLengthOf(it.text) }

        assertEquals(units, harness.queue.estimatedMessageRemainingSeconds(msPerUnitAt1x = 1_000.0, rate = 1f))
        assertEquals(
            kotlin.math.ceil(units / 2.0).toInt(),
            harness.queue.estimatedMessageRemainingSeconds(msPerUnitAt1x = 1_000.0, rate = 2f),
        )

        harness.queue.stop()
        assertNull(harness.queue.estimatedMessageRemainingSeconds(msPerUnitAt1x = 1_000.0, rate = 1f))
    }

    @Test
    fun restartingTheSamePassagePublishesANewSessionAndRetainsItsTimelinePosition() {
        val base = mappedMessage(text = "Hello.", sender = "Alice")
        val message = base.copy(timelineAt = 42uL, chunks = base.chunks.map { it.copy(timelineAt = 42uL) })
        val harness = startedQueue(message)
        val first = harness.state

        harness.queue.start(listOf(message))
        val restarted = harness.state

        assertNotEquals(first.sessionId, restarted.sessionId)
        assertEquals(42uL, restarted.passage?.timelineAt)
    }

    @Test
    fun activeRangePublishesAStableVisibleWordAfterSenderPrefixNormalization() {
        val harness = startedQueue(mappedMessage(text = "Hello world.", sender = "Alice"))
        val submitted = harness.enqueued.single().first

        assertEquals("Alice: Hello world.", submitted.text)
        assertEquals(TtsTextRange(0, 7), submitted.senderPrefix)
        assertEquals(TtsPassage("m1", 0), harness.passage)

        harness.range(start = 13, end = 18)

        assertEquals(
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                visibleWord = listOf(TtsVisibleTextSpan("plain", 6, 11)),
            ),
            harness.passage,
        )
    }

    @Test
    fun oneVisibleWordCanSpanFormattingLeaves() {
        val queued = mappedMessage(text = "important.")
        val spans =
            listOf(
                TtsSpokenTextSpan(TtsTextRange(0, 5), TtsVisibleTextSpan("b0/n0", 0, 5)),
                TtsSpokenTextSpan(TtsTextRange(5, 9), TtsVisibleTextSpan("b0/n1/n0", 0, 4)),
            )
        val harness = startedQueue(queued.copy(chunks = listOf(queued.chunks.single().copy(visibleSpans = spans))))

        harness.range(start = 0, end = 9)

        assertEquals(
            listOf(TtsVisibleTextSpan("b0/n0", 0, 5), TtsVisibleTextSpan("b0/n1/n0", 0, 4)),
            harness.passage?.visibleWord,
        )
    }

    @Test
    fun invalidActiveRangesFallBackWhileStaleRangesAreInert() {
        val harness = startedQueue(mappedMessage(text = "Hello e\u0301clair world."))
        val staleId = harness.utteranceId(0)

        harness.range(start = 0, end = 5)
        val hello = harness.passage
        assertTrue(harness.hasVisibleWord)
        harness.queue.onRangeStart("malformed", start = 0, end = 1, frame = 0)
        assertEquals(hello, harness.passage)

        val sentenceFallback = TtsPassage("m1", 0)
        listOf(-1 to 2, 0 to 100, 0 to 11, 5 to 6, 6 to 7, 13 to 14).forEach { (start, end) ->
            harness.queue.onRangeStart(staleId, start = start, end = end, frame = 0)
            assertEquals(sentenceFallback, harness.passage)
        }

        harness.queue.pause()
        val frozen = harness.passage
        harness.queue.resume()
        assertEquals(sentenceFallback, harness.passage)
        harness.queue.onRangeStart(staleId, start = 0, end = 5, frame = 0)
        assertEquals(sentenceFallback, harness.passage)
        assertTrue(frozen != null)
    }

    @Test
    fun pauseFreezesTheLastWordWhileResumeNavigationAndAppendResetToSentenceFallback() {
        val harness = startedQueue(mappedMessage(text = "First. Second."))
        val firstId = harness.utteranceId(0)
        harness.range(start = 0, end = 5)
        val word = harness.passage

        harness.queue.pause()
        assertEquals(word, harness.passage)
        harness.queue.resume()
        assertEquals(TtsPassage("m1", 0), harness.passage)
        harness.queue.onRangeStart(firstId, start = 0, end = 5, frame = 0)
        assertEquals(TtsPassage("m1", 0), harness.passage)

        assertEquals(TtsNavigationOutcome.Moved, harness.queue.skipNextSentence())
        assertEquals(TtsPassage("m1", 1), harness.passage)
        harness.range(start = 0, end = 6, position = harness.enqueued.lastIndex)
        assertTrue(harness.hasVisibleWord)

        assertTrue(harness.queue.append(listOf(mappedMessage(text = "Third.", id = "m2", sender = "Bob"))))
        assertEquals(TtsPassage("m1", 1), harness.passage)
    }

    @Test
    fun retainedPreparingStatePreservesTheFrozenPassageWhenSeekFails() {
        val harness = startedQueue(mappedMessage(text = "Word."))
        harness.range(start = 0, end = 4)
        val visibleWord = harness.passage

        assertTrue(harness.queue.deferForTargetSeek())
        harness.complete(0)
        assertTrue(harness.state is TtsState.Preparing)

        harness.queue.settleEdgeRequest(TtsEdgeSettlement.Retained)

        assertTrue(harness.state is TtsState.Paused)
        assertEquals(visibleWord, harness.passage)
    }

    @Test
    fun completionErrorStopAndRequeueClearWordRangeState() {
        val harness = startedQueue(mappedMessage(text = "One. Two."))
        harness.range(start = 0, end = 3)
        assertTrue(harness.hasVisibleWord)

        harness.complete(0)
        assertEquals(TtsPassage("m1", 1), harness.passage)
        harness.range(start = 0, end = 3, position = 1)
        harness.queue.refreshPendingChunksAtNextBoundary()
        harness.complete(1)
        assertTrue(harness.state is TtsState.Idle)
        assertNull(harness.passage)

        harness.queue.start(listOf(mappedMessage(text = "Error.", id = "m2")))
        harness.range(start = 0, end = 5, position = 2)
        val frozenBeforeError = harness.passage
        harness.queue.onError(harness.utteranceId(2), TextToSpeech.ERROR)
        assertEquals(frozenBeforeError, harness.passage)
        harness.range(start = 0, end = 2, position = 2)
        assertEquals(frozenBeforeError, harness.passage)

        harness.queue.failBeforePlayback(TtsError.Synthesis, chunkCount = 1, messageCount = 1, messagePreview = "Fail.")
        assertNull(harness.passage)

        harness.queue.start(listOf(mappedMessage(text = "Stop.", id = "m3")))
        harness.range(start = 0, end = 4, position = 3)
        harness.queue.stop()
        assertNull(harness.passage)
    }

    @Test
    fun hardSplitFragmentsNeverPublishAsCompleteVisibleWords() {
        val harness =
            startedQueue(
                mappedMessage(
                    text = "supercalifragilisticexpialidocious",
                    maxChunkLength = 8,
                    projectionId = "projection-m1",
                ),
            )

        val first = harness.enqueued.first()
        assertEquals("supercal", first.first.text)
        harness.range(start = 0, end = first.first.text.length)

        assertEquals(TtsPassage("m1", 0, "projection-m1"), harness.passage)
    }

    @Test
    fun hardSplitThroughACombiningClusterNeverPublishesThePartialCluster() {
        val harness =
            startedQueue(
                mappedMessage(text = "abcdefge\u0301", maxChunkLength = 8, projectionId = "projection-m1"),
            )

        val first = harness.enqueued.first()
        assertEquals("abcdefge", first.first.text)
        harness.range(start = 0, end = first.first.text.length)

        assertEquals(TtsPassage("m1", 0, "projection-m1"), harness.passage)
    }

    @Test
    fun rangeThatBisectsASurrogatePairUsesTheSentenceFallback() {
        val harness = startedQueue(mappedMessage(text = "\uD801\uDC00word.", projectionId = "projection-m1"))

        harness.range(start = 0, end = 1)

        assertEquals(TtsPassage("m1", 0, "projection-m1"), harness.passage)
    }

    @Test
    fun rateRequeueRejectsOldRangesAndPublishesTheNewGenerationFallback() {
        val harness = startedQueue(mappedMessage(text = "One. Two. Three.", projectionId = "projection-m1"))
        val firstGenerationSecond = harness.utteranceId(1)

        harness.queue.refreshPendingChunksAtNextBoundary()
        harness.complete(0)

        assertEquals(TtsPassage("m1", 1, "projection-m1"), harness.passage)
        harness.queue.onRangeStart(firstGenerationSecond, start = 0, end = 3, frame = 0)
        assertEquals(TtsPassage("m1", 1, "projection-m1"), harness.passage)

        harness.range(start = 0, end = 3, position = harness.enqueued.size - 2)
        assertTrue(harness.hasVisibleWord)
    }

    @Test
    fun windowReplacementChangesProjectionIdentityAndRejectsTheOldRange() {
        val harness = startedQueue(mappedMessage(text = "Old word.", projectionId = "projection-m1-original"))
        val staleId = harness.enqueued.single().second
        harness.range(start = 0, end = 3)
        assertTrue(harness.hasVisibleWord)

        val replacement = mappedMessage(text = "New word.", projectionId = "projection-m1-edited")
        assertTrue(harness.replaceWith("m1", TtsWindowSentenceTarget.First, replacement))

        assertEquals(TtsPassage("m1", 0, "projection-m1-edited"), harness.passage)
        harness.queue.onRangeStart(staleId, start = 0, end = 3, frame = 0)
        assertEquals(TtsPassage("m1", 0, "projection-m1-edited"), harness.passage)
    }

    @Test
    fun onDoneAdvancesTheChunkAndCompletesAtChunkCount() {
        val harness = startedQueue(anonymousMessage("First.", "Second."))
        assertEquals(speakingTts(0, 2, 0, 1, "First. Second.", sentenceIndex = 0, sentenceCount = 2), harness.state)
        assertEquals(listOf(0, 1), harness.enqueuedIndices())

        harness.complete(0)
        assertEquals(speakingTts(1, 2, 0, 1, "First. Second.", sentenceIndex = 1, sentenceCount = 2), harness.state)

        harness.complete(1)
        assertEquals(idleTts(2, 2, 1, 1, "First. Second.", sentenceIndex = 2, sentenceCount = 2), harness.state)
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun pauseThenResumeRestartsAtThePausedChunk() {
        val harness = startedQueue(anonymousMessage("One.", "Two.", "Three."))
        harness.complete(0)

        harness.queue.pause()
        assertEquals(pausedTts(1, 3, 0, 1, "One. Two. Three.", sentenceIndex = 1, sentenceCount = 3), harness.state)
        harness.queue.resume()

        assertEquals(speakingTts(1, 3, 0, 1, "One. Two. Three.", sentenceIndex = 1, sentenceCount = 3), harness.state)
        assertEquals(listOf(1, 2), harness.lastEnqueuedIndices(2))
        assertEquals(2, harness.stopCalls)
    }

    @Test
    fun resumeAtChangedSpeakerMessageRestoresItsAnnouncement() {
        val harness = startedQueue(aliceMessage("First."), bobMessage("Second."))
        harness.complete(0)

        harness.queue.pause()
        harness.queue.resume()

        assertEquals("Bob: Second.", harness.lastSpokenText)
    }

    @Test
    fun networkFailureIsDistinctFromOtherSynthesisFailures() {
        listOf(TextToSpeech.ERROR_NETWORK, TextToSpeech.ERROR_NETWORK_TIMEOUT).forEach { errorCode ->
            val harness = startedQueue(anonymousMessage("One."))

            harness.queue.onError(harness.utteranceId(0), errorCode)

            val failure = harness.pausedState
            assertEquals(TtsError.Network, failure.error)
            assertEquals(0, failure.chunkIndex)
            assertEquals(1, failure.chunkCount)
            assertEquals(0, failure.sentenceIndexWithinMessage)
            assertEquals(1, failure.sentenceCountWithinMessage)
        }
    }

    @Test
    fun immediateEnqueueFailureDoesNotLeavePlaybackStuck() {
        val harness = TtsQueueHarness(enqueueResult = TextToSpeech.ERROR)

        harness.queue.start(listOf(anonymousMessage("One.")))

        val failure = harness.pausedState
        assertEquals(TtsError.Synthesis, failure.error)
        assertEquals(2, harness.stopCalls)
        assertEquals(0, harness.terminalCalls)
    }

    @Test
    fun outOfOrderCompletionCannotSkipTheCurrentChunk() {
        val harness = startedQueue(anonymousMessage("One.", "Two.", "Three."))

        // Future chunk 1 finishes before chunk 0: stay on chunk 0 and record buffered completion.
        assertEquals(TtsDoneOutcome.Buffered, harness.queue.onDone(harness.utteranceId(1)))
        assertEquals(speakingTts(0, 3, 0, 1, "One. Two. Three.", sentenceIndex = 0, sentenceCount = 3), harness.state)
        // Duplicate out-of-order completion is inert.
        assertEquals(TtsDoneOutcome.Ignored, harness.queue.onDone(harness.utteranceId(1)))

        // Completing chunk 0 drains buffered chunk 1 in order and lands on chunk 2.
        assertEquals(TtsDoneOutcome.Advanced(2, 0..1), harness.queue.onDone(harness.utteranceId(0)))
        assertEquals(speakingTts(2, 3, 0, 1, "One. Two. Three.", sentenceIndex = 2, sentenceCount = 3), harness.state)
        // Stale callbacks for retired chunks remain inert.
        assertEquals(TtsDoneOutcome.Ignored, harness.queue.onDone(harness.utteranceId(0)))
        assertEquals(TtsDoneOutcome.Ignored, harness.queue.onDone(harness.utteranceId(1)))
    }

    @Test
    fun lateErrorFromACompletedChunkCannotRegressPlayback() {
        val harness = startedQueue(anonymousMessage("One.", "Two."))
        harness.complete(0)

        harness.queue.onError(harness.utteranceId(0), TextToSpeech.ERROR_NETWORK)

        assertEquals(speakingTts(1, 2, 0, 1, "One. Two.", sentenceIndex = 1, sentenceCount = 2), harness.state)
    }

    @Test
    fun pauseClearsAPendingRateRefreshSoResumeDoesNotRestartAtTheBoundary() {
        val harness = startedQueue(anonymousMessage("One.", "Two.", "Three."))
        harness.queue.refreshPendingChunksAtNextBoundary()
        harness.queue.pause()
        harness.queue.resume()
        val enqueuedAfterResume = harness.enqueued.size
        val stopsAfterResume = harness.stopCalls

        // First utterance of the resumed generation completes — a leaked
        // refresh flag would needlessly stop and re-enqueue everything here.
        harness.complete(3)

        assertEquals(speakingTts(1, 3, 0, 1, "One. Two. Three.", sentenceIndex = 1, sentenceCount = 3), harness.state)
        assertEquals(enqueuedAfterResume, harness.enqueued.size)
        assertEquals(stopsAfterResume, harness.stopCalls)
    }

    @Test
    fun aMessageWithoutChunksCannotEnterTheQueue() {
        val harness = TtsQueueHarness()
        val empty =
            TtsQueuedMessage(senderKey = "alice", senderDisplayName = "Alice", preview = "", chunks = emptyList())

        assertThrows(IllegalArgumentException::class.java) { harness.queue.start(listOf(empty)) }

        val appendHarness = startedQueue(bobMessage("One."))
        assertThrows(IllegalArgumentException::class.java) { appendHarness.queue.append(listOf(empty)) }
    }

    @Test
    fun staleCallbacksAreIgnoredAfterRestartingAtLaterSentence() {
        val message = aliceMessage("One.", "Two.", "Three.")
        val harness = startedQueue(message)
        val staleUtterance = harness.utteranceId(0)

        harness.queue.start(listOf(message), startSentenceIndex = 2)
        harness.queue.onDone(staleUtterance)

        assertEquals(
            speakingTts(
                2,
                3,
                0,
                1,
                "One. Two. Three.",
                sentenceIndex = 2,
                sentenceCount = 3,
                messageProgressGeneration = 2,
            ).copy(sessionId = 1),
            harness.state,
        )
    }

    /** Bounded lookahead submits three chunks on start, tops up on completion, and avoids rate-change storms. */
    @Test
    fun boundedLookaheadSubmitsThreeChunksInitiallyAndTopsUpWithoutRateStorms() {
        val tenSentences = Array(10) { "Sentence $it." }
        val harness = startedQueue(aliceMessage(*tenSentences))

        assertEquals(listOf(0, 1, 2), harness.enqueuedIndices())

        // onStarted on chunk 0 keeps the 3-chunk window intact without over-submitting.
        harness.queue.onStarted(harness.utteranceId(0))
        assertEquals(listOf(0, 1, 2), harness.enqueuedIndices())

        // Completing chunk 0 advances to chunk 1 and tops up chunk 3.
        harness.complete(0)
        assertEquals(listOf(0, 1, 2, 3), harness.enqueuedIndices())

        // A mid-playback rate refresh only re-submits the 3-chunk lookahead window, not all remaining chunks.
        val countBeforeRefresh = harness.enqueued.size
        harness.queue.refreshPendingChunksAtNextBoundary()
        harness.complete(1)
        assertEquals(listOf(2, 3, 4), harness.enqueued.drop(countBeforeRefresh).map { it.first.index })

        // Appending more messages behind a full lookahead window defers submission until playback approaches the tail.
        val countBeforeAppend = harness.enqueued.size
        assertTrue(harness.queue.append(listOf(bobMessage("Tail.", id = "m2"))))
        assertEquals(countBeforeAppend, harness.enqueued.size)
    }

    /** Zero-allocation utterance ID parsing accepts valid IDs and rejects malformed, stale, or overflowing inputs. */
    @Test
    fun parseTtsUtteranceIndexValidatesFormatGenerationAndBounds() {
        assertEquals(0, parseTtsUtteranceIndex("whitenoise.tts.1.0", expectedGeneration = 1L, chunkCount = 5))
        assertEquals(4, parseTtsUtteranceIndex("whitenoise.tts.42.4", expectedGeneration = 42L, chunkCount = 5))
        listOf(
            null,
            "",
            "other.tts.1.0",
            "whitenoise.tts.2.0",
            "whitenoise.tts.1.5",
            "whitenoise.tts.1.-1",
            "whitenoise.tts.1.",
            "whitenoise.tts..0",
            "whitenoise.tts.1.0.2",
            "whitenoise.tts.99999999999999999999.0",
            "whitenoise.tts.1.99999999999",
        ).forEach { candidate ->
            assertNull(parseTtsUtteranceIndex(candidate, expectedGeneration = 1L, chunkCount = 5))
        }
    }

    private fun mappedMessage(
        text: String,
        id: String = "m1",
        sender: String = "",
        maxChunkLength: Int = 4_000,
        projectionId: String = "",
    ): TtsQueuedMessage {
        val chunks = TtsChunker.chunk(text, java.util.Locale.US, maxChunkLength = maxChunkLength)
        return TtsQueuedMessage(
            senderKey = "alice",
            senderDisplayName = sender,
            preview = text,
            messageIdHex = id,
            projectionId = projectionId,
            chunks =
                chunks.map { chunk ->
                    chunk.copy(
                        messageIdHex = id,
                        projectionId = projectionId,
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
