package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import org.junit.Assert.assertEquals
import org.junit.Test

class TtsPlaybackQueueNavigationTest {
    @Test
    fun seekWithinMessageRestartsAtTargetWithoutRepeatingSender() {
        val harness = startedQueue(aliceMessage("One.", "Two.", "Three.", id = "message-0"))
        harness.complete(0)

        assertEquals(TtsSeekResult.Repositioned, harness.queue.seekTo("message-0", 2))

        assertEquals(speakingTts(2, 3, 0, 1, "One. Two. Three.", sentenceIndex = 2, sentenceCount = 3), harness.state)
        assertEquals("Three.", harness.lastSpokenText)
    }

    @Test
    fun seekAcrossMessagesAnnouncesTargetSender() {
        val harness =
            startedQueue(aliceMessage("One.", id = "message-0"), bobMessage("Two.", "Three.", id = "message-1"))

        assertEquals(TtsSeekResult.RepositionedAcrossMessages, harness.queue.seekTo("message-1", 1))

        assertEquals("Bob: Three.", harness.lastSpokenText)
    }

    @Test
    fun seekAfterWindowShiftClassifiesCrossMessageFromStableIdentity() {
        val harness = startedQueue(bobMessage("One.", id = "message-1"), carolMessage("Two.", id = "message-2"))
        assertEquals(
            true,
            harness.replaceWith(
                "message-1",
                TtsWindowSentenceTarget.First,
                aliceMessage("Zero.", id = "message-0"),
                bobMessage("One.", id = "message-1"),
                carolMessage("Two.", id = "message-2"),
            ),
        )

        val beforeSameMessageSeek = harness.enqueued.size
        assertEquals(TtsSeekResult.Repositioned, harness.queue.seekTo("message-1", 0))
        assertEquals("One.", harness.spokenText(beforeSameMessageSeek))
        val beforeCrossMessageSeek = harness.enqueued.size
        assertEquals(TtsSeekResult.RepositionedAcrossMessages, harness.queue.seekTo("message-2", 0))
        assertEquals("Carol: Two.", harness.spokenText(beforeCrossMessageSeek))
    }

    @Test
    fun seekToCurrentSentenceExplicitlyRestartsIt() {
        val harness = startedQueue(aliceMessage("One.", "Two.", id = "message-0"))
        val submissionsBeforeSeek = harness.enqueued.size

        assertEquals(TtsSeekResult.Repositioned, harness.queue.seekTo("message-0", 0))

        assertEquals(submissionsBeforeSeek + 2, harness.enqueued.size)
        assertEquals("One.", harness.spokenText(submissionsBeforeSeek))
    }

    @Test
    fun seekInvalidatesAnArmedEdgeSettlement() {
        val harness = startedQueue(aliceMessage("One.", "Two.", id = "message-0"))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))

        assertEquals(TtsSeekResult.Repositioned, harness.queue.seekTo("message-0", 1))
        val afterSeek = harness.state
        harness.queue.settleEdgeRequest(TtsEdgeSettlement.CompletedSession)

        assertEquals(afterSeek, harness.state)
        assertEquals(0, harness.terminalCalls)
    }

    @Test
    fun seekReportsEveryFailureWithoutMoving() {
        val harness = TtsQueueHarness()
        assertEquals(TtsSeekResult.SessionInactive, harness.queue.seekTo("message-0", 0))
        harness.queue.start(listOf(aliceMessage("One.", id = "message-0")))
        val before = harness.state

        assertEquals(TtsSeekResult.MessageNotInWindow, harness.queue.seekTo("missing", 0))
        assertEquals(TtsSeekResult.SentenceOutOfRange, harness.queue.seekTo("message-0", -1))
        assertEquals(TtsSeekResult.SentenceOutOfRange, harness.queue.seekTo("message-0", 1))
        assertEquals(before, harness.state)
    }

    @Test
    fun skipPreviousMessageFromLaterSentenceStartsPreviousMessage() {
        val harness =
            startedQueue(
                aliceMessage("Alpha."),
                bobMessage("Beta one.", "Beta two.", "Beta three."),
                carolMessage("Gamma."),
            )
        harness.complete(0, 1, 2)
        assertEquals(
            speakingTts(
                3,
                5,
                1,
                3,
                "Beta one. Beta two. Beta three.",
                sentenceIndex = 2,
                sentenceCount = 3,
                messageProgressFraction = 2f / 3f,
            ),
            harness.state,
        )

        harness.queue.skipPreviousMessage()

        assertEquals(speakingTts(0, 5, 0, 3, "Alpha.", sentenceIndex = 0, sentenceCount = 1), harness.state)
        assertEquals(listOf(0, 1, 2), harness.lastEnqueuedIndices(3))
        assertEquals("Alice: Alpha.", harness.lastSpokenTexts(3).first())
    }

    @Test
    fun skipNextMessageFromFirstSentenceStartsFollowingMessage() {
        val harness = startedQueue(aliceMessage("Alpha."), bobMessage("Beta one.", "Beta two."), carolMessage("Gamma."))
        harness.complete(0)
        assertEquals(
            speakingTts(1, 4, 1, 3, "Beta one. Beta two.", sentenceIndex = 0, sentenceCount = 2),
            harness.state,
        )

        harness.queue.skipNextMessage()

        assertEquals(speakingTts(3, 4, 2, 3, "Gamma.", sentenceIndex = 0, sentenceCount = 1), harness.state)
        assertEquals(listOf(3), harness.lastEnqueuedIndices(1))
        assertEquals("Carol: Gamma.", harness.lastSpokenText)
    }

    @Test
    fun skipRequeuesFromTheAdjacentMessageAndIgnoresStaleCallbacks() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two."), carolMessage("Three."))
        val staleFirstId = harness.utteranceId(0)

        harness.queue.skipNextMessage()
        assertEquals(speakingTts(1, 3, 1, 3, "Two."), harness.state)
        assertEquals(listOf(1, 2), harness.lastEnqueuedIndices(2))

        harness.queue.onDone(staleFirstId)
        assertEquals(speakingTts(1, 3, 1, 3, "Two."), harness.state)

        harness.queue.skipPreviousMessage()
        assertEquals(speakingTts(0, 3, 0, 3, "One."), harness.state)
        assertEquals(listOf(0, 1, 2), harness.lastEnqueuedIndices(3))
    }

    @Test
    fun skipNextMessageAtLastMessageCompletesPlayback() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two."))
        harness.complete(0)

        harness.queue.skipNextMessage()

        assertEquals(idleTts(2, 2, 2, 2, "Two.", sentenceIndex = 1, sentenceCount = 1), harness.state)
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun skipPreviousMessageAtFirstMessageRestartsItWithoutReannouncingTheSender() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two."))

        harness.queue.skipPreviousMessage()

        assertEquals(speakingTts(0, 2, 0, 2, "One."), harness.state)
        // Alice was announced when the session started — a same-message
        // restart never repeats the prefix.
        assertEquals("One.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun skipNextSentenceMovesOneSentenceWithinTheMessageWithoutAnnouncement() {
        val harness = startedQueue(aliceMessage("One.", "Two.", "Three."))

        harness.queue.skipNextSentence()

        assertEquals(speakingTts(1, 3, 0, 1, "One. Two. Three.", sentenceIndex = 1, sentenceCount = 3), harness.state)
        assertEquals(listOf(1, 2), harness.lastEnqueuedIndices(2))
        assertEquals("Two.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun skipPreviousSentenceBackToTheMessageFirstSentenceDoesNotReannounce() {
        val harness = startedQueue(aliceMessage("Alpha."), bobMessage("Beta one.", "Beta two."))
        harness.complete(0, 1)
        assertEquals(
            speakingTts(2, 3, 1, 2, "Beta one. Beta two.", sentenceIndex = 1, sentenceCount = 2),
            harness.state,
        )

        harness.queue.skipPreviousSentence()

        assertEquals(
            speakingTts(
                1,
                3,
                1,
                2,
                "Beta one. Beta two.",
                sentenceIndex = 0,
                sentenceCount = 2,
                messageProgressFraction = 0.5f,
            ),
            harness.state,
        )
        assertEquals("Beta one.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun aSentenceSplitAcrossChunksIsOneNavigationStepEachWay() {
        val harness =
            startedQueue(
                aliceMessage("Alpha."),
                ttsMessageWithChunks(
                    senderKey = "bob",
                    senderDisplayName = "Bob",
                    preview = "Long sentence. Short.",
                    chunks = listOf("Long part one" to 0, "long part two" to 0, "Short." to 1),
                ),
            )
        harness.complete(0, 1)
        // Mid split sentence: both chunks report the same logical sentence.
        assertEquals(
            speakingTts(
                2,
                4,
                1,
                2,
                "Long sentence. Short.",
                sentenceIndex = 0,
                sentenceCount = 2,
                messageProgressFraction = 13f / 32f,
            ),
            harness.state,
        )

        harness.queue.skipNextSentence()
        assertEquals(
            speakingTts(3, 4, 1, 2, "Long sentence. Short.", sentenceIndex = 1, sentenceCount = 2),
            harness.state,
        )
        assertEquals("Short.", harness.lastSpokenText)

        harness.queue.skipPreviousSentence()
        assertEquals(
            speakingTts(
                1,
                4,
                1,
                2,
                "Long sentence. Short.",
                sentenceIndex = 0,
                sentenceCount = 2,
                messageProgressFraction = 0.5f,
            ),
            harness.state,
        )
        assertEquals("Long part one", harness.lastSpokenTexts(3).first())
    }

    @Test
    fun skipNextSentenceAcrossTheMessageBoundaryAnnouncesTheNewSender() {
        val harness = startedQueue(aliceMessage("A one.", "A two."), aliceMessage("B one."))
        harness.complete(0)

        // Crossing from a non-first sentence still announces exactly once.
        harness.queue.skipNextSentence()

        assertEquals(speakingTts(2, 3, 1, 2, "B one.", sentenceIndex = 0, sentenceCount = 1), harness.state)
        assertEquals("Alice: B one.", harness.lastSpokenText)
    }

    @Test
    fun skipPreviousSentenceAcrossTheBoundaryTargetsTheFinalSentenceAndAnnounces() {
        val harness = startedQueue(aliceMessage("A one.", "A two."), bobMessage("B one."))
        harness.complete(0, 1)
        assertEquals(speakingTts(2, 3, 1, 2, "B one.", sentenceIndex = 0, sentenceCount = 1), harness.state)

        harness.queue.skipPreviousSentence()

        assertEquals(speakingTts(1, 3, 0, 2, "A one. A two.", sentenceIndex = 1, sentenceCount = 2), harness.state)
        // The announcement was consumed by the mid-message target; the next
        // message keeps its own announcement.
        assertEquals(listOf("Alice: A two.", "Bob: B one."), harness.lastSpokenTexts(2))
    }

    @Test
    fun skipNextSentenceAtTheFinalQueueSentenceCompletesPlayback() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two.", "Three."))
        harness.complete(0, 1)

        harness.queue.skipNextSentence()

        assertEquals(idleTts(3, 3, 2, 2, "Two. Three.", sentenceIndex = 2, sentenceCount = 2), harness.state)
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun skipPreviousSentenceAtTheFirstQueueSentenceRestartsTheFirstChunk() {
        val harness = startedQueue(aliceMessage("One.", "Two."))

        harness.queue.skipPreviousSentence()

        assertEquals(speakingTts(0, 2, 0, 1, "One. Two.", sentenceIndex = 0, sentenceCount = 2), harness.state)
        // The start already announced Alice — repeated presses at the queue
        // head restart the sentence without re-announcing her.
        assertEquals("One.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun sentenceSkipRequeuesIgnoreStaleDoneAndErrorCallbacks() {
        val harness = startedQueue(aliceMessage("One.", "Two.", "Three."))
        val staleFirstId = harness.utteranceId(0)

        harness.queue.skipNextSentence()
        val repositioned = speakingTts(1, 3, 0, 1, "One. Two. Three.", sentenceIndex = 1, sentenceCount = 3)
        assertEquals(repositioned, harness.state)

        harness.queue.onDone(staleFirstId)
        assertEquals(repositioned, harness.state)

        harness.queue.onError(staleFirstId, TextToSpeech.ERROR_NETWORK)
        assertEquals(repositioned, harness.state)
    }

    @Test
    fun pausedMessageNavigationRepositionsWithoutSpeakingUntilResume() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two.", "Three."))
        harness.queue.pause()
        val enqueuedBeforeNavigation = harness.enqueued.size

        harness.queue.skipNextMessage()

        assertEquals(pausedTts(1, 3, 1, 2, "Two. Three.", sentenceIndex = 0, sentenceCount = 2), harness.state)
        assertEquals(enqueuedBeforeNavigation, harness.enqueued.size)

        harness.queue.resume()

        assertEquals(speakingTts(1, 3, 1, 2, "Two. Three.", sentenceIndex = 0, sentenceCount = 2), harness.state)
        assertEquals(listOf(1, 2), harness.lastEnqueuedIndices(2))
        assertEquals("Bob: Two.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun pausedSentenceNavigationWithinTheMessageStaysUnannouncedOnResume() {
        val harness = startedQueue(aliceMessage("One.", "Two.", "Three."))
        harness.complete(0)
        harness.queue.pause()
        val enqueuedBeforeNavigation = harness.enqueued.size

        harness.queue.skipPreviousSentence()

        assertEquals(
            pausedTts(
                0,
                3,
                0,
                1,
                "One. Two. Three.",
                sentenceIndex = 0,
                sentenceCount = 3,
                messageProgressFraction = 1f / 3f,
            ),
            harness.state,
        )
        assertEquals(enqueuedBeforeNavigation, harness.enqueued.size)

        harness.queue.resume()

        assertEquals(
            speakingTts(
                0,
                3,
                0,
                1,
                "One. Two. Three.",
                sentenceIndex = 0,
                sentenceCount = 3,
                messageProgressFraction = 1f / 3f,
            ),
            harness.state,
        )
        assertEquals("One.", harness.lastSpokenTexts(3).first())
    }

    @Test
    fun pausedCrossMessageAnnouncementSurvivesALaterSameMessageReposition() {
        val harness = startedQueue(aliceMessage("One."), bobMessage("Two.", "Three."))
        harness.queue.pause()

        harness.queue.skipNextMessage()
        harness.queue.skipNextSentence()
        assertEquals(pausedTts(2, 3, 1, 2, "Two. Three.", sentenceIndex = 1, sentenceCount = 2), harness.state)

        harness.queue.resume()

        // Bob's sender was never spoken, so the deferred announcement lands
        // on the resumed sentence even though the last step stayed in-message.
        assertEquals("Bob: Three.", harness.lastSpokenText)
    }

    @Test
    fun pausedNavigationToTheFinalMessageEndCompletesWithoutSpeaking() {
        val harness = startedQueue(aliceMessage("One."))
        harness.queue.pause()
        val enqueuedBeforeNavigation = harness.enqueued.size

        harness.queue.skipNextMessage()

        assertEquals(idleTts(1, 1, 1, 1, "One.", sentenceIndex = 1, sentenceCount = 1), harness.state)
        assertEquals(enqueuedBeforeNavigation, harness.enqueued.size)
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun appendAddsANavigableMessageAndUpdatesPreview() {
        val harness = startedQueue(aliceMessage("First."))
        harness.queue.append(listOf(bobMessage("Second.")))

        assertEquals(speakingTts(0, 2, 0, 2, "First."), harness.state)

        harness.queue.skipNextMessage()
        assertEquals(speakingTts(1, 2, 1, 2, "Second."), harness.state)
        assertEquals("Bob: Second.", harness.lastSpokenText)

        harness.queue.skipPreviousMessage()
        assertEquals(speakingTts(0, 2, 0, 2, "First."), harness.state)
        assertEquals("Alice: First.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun appendedMessagesParticipateInSentenceNavigationWithoutStaleCounts() {
        val harness = startedQueue(aliceMessage("First."))
        harness.queue.append(listOf(bobMessage("Second.", "Third.")))

        harness.queue.skipNextSentence()
        assertEquals(speakingTts(1, 3, 1, 2, "Second. Third.", sentenceIndex = 0, sentenceCount = 2), harness.state)
        assertEquals(listOf("Bob: Second.", "Third."), harness.lastSpokenTexts(2))

        harness.queue.skipNextSentence()
        assertEquals(speakingTts(2, 3, 1, 2, "Second. Third.", sentenceIndex = 1, sentenceCount = 2), harness.state)
        assertEquals("Third.", harness.lastSpokenText)
    }

    @Test
    fun sameSenderJumpStillAnnouncesTheDestinationSpeaker() {
        val harness = startedQueue(aliceMessage("First."), aliceMessage("Second."))
        harness.complete(0)
        harness.queue.skipPreviousMessage()

        assertEquals("Alice: First.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun sameSenderForwardJumpStillAnnouncesTheDestinationSpeaker() {
        val harness = startedQueue(aliceMessage("First."), aliceMessage("Second."))

        harness.queue.skipNextMessage()

        assertEquals("Alice: Second.", harness.lastSpokenText)
    }

    @Test
    fun skipNextSentenceFromASplitSentenceStartLandsOnTheFollowingSentence() {
        val harness =
            startedQueue(
                ttsMessageWithChunks(
                    senderKey = "alice",
                    senderDisplayName = "Alice",
                    preview = "Long sentence. Short.",
                    chunks = listOf("Long part one" to 0, "long part two" to 0, "Short." to 1),
                ),
            )
        assertEquals(
            speakingTts(0, 3, 0, 1, "Long sentence. Short.", sentenceIndex = 0, sentenceCount = 2),
            harness.state,
        )

        harness.queue.skipNextSentence()

        // Both chunks of the split sentence are skipped in one step, never
        // just the next raw chunk.
        assertEquals(
            speakingTts(2, 3, 0, 1, "Long sentence. Short.", sentenceIndex = 1, sentenceCount = 2),
            harness.state,
        )
        assertEquals("Short.", harness.lastSpokenText)
    }

    @Test
    fun pausedNoOpPreviousTapAtTheHeadKeepsTheSuppressedResume() {
        val harness = startedQueue(aliceMessage("One.", "Two."))
        harness.complete(0)
        harness.queue.pause()
        harness.queue.skipPreviousSentence()
        val expectedPaused =
            pausedTts(
                0,
                2,
                0,
                1,
                "One. Two.",
                sentenceIndex = 0,
                sentenceCount = 2,
                messageProgressFraction = 0.5f,
            )
        assertEquals(expectedPaused, harness.state)

        // Already at the queue head — the tap moves nothing and must not
        // upgrade the pending suppression.
        harness.queue.skipPreviousSentence()

        assertEquals(expectedPaused, harness.state)

        harness.queue.resume()

        assertEquals("One.", harness.lastSpokenTexts(2).first())
    }

    @Test
    fun pausedRoundTripBackToThePausedMessageResumesWithoutReannouncing() {
        val harness = startedQueue(bobMessage("One."), aliceMessage("Two."))
        harness.complete(0)
        harness.queue.pause()

        harness.queue.skipPreviousMessage()
        harness.queue.skipNextMessage()
        assertEquals(pausedTts(1, 2, 1, 2, "Two."), harness.state)

        harness.queue.resume()

        // Alice was already heard when playback paused inside her message, so
        // the round trip resumes without her prefix.
        assertEquals("Two.", harness.lastSpokenText)
    }

    @Test
    fun appendWhilePausedRefreshesCountsWithoutEnqueuingUntilResume() {
        val harness = startedQueue(aliceMessage("First."))
        harness.queue.pause()
        val enqueuedBeforeAppend = harness.enqueued.size

        harness.queue.append(listOf(bobMessage("Second.", "Third.")))

        assertEquals(pausedTts(0, 3, 0, 2, "First.", sentenceIndex = 0, sentenceCount = 1), harness.state)
        assertEquals(enqueuedBeforeAppend, harness.enqueued.size)

        harness.queue.resume()

        assertEquals(speakingTts(0, 3, 0, 2, "First.", sentenceIndex = 0, sentenceCount = 1), harness.state)
        assertEquals(listOf(0, 1, 2), harness.lastEnqueuedIndices(3))
    }
}
