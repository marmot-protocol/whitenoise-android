package dev.ipf.whitenoise.android.audio.tts

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Edge deferral and identity-keyed window replacement for the playback queue —
 * the affordances history paging builds on.
 */
class TtsPlaybackQueueWindowTest {
    @Test
    fun deferredNextMessageAtTailReportsTheEdgeWithoutCompleting() {
        val harness = startedQueue(aliceMessage("One.", id = "a"), bobMessage("Two.", id = "b"))
        harness.complete(0)
        val stateAtTail = harness.state

        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))

        assertEquals(stateAtTail, harness.state)
        assertEquals(0, harness.terminalCalls)

        // Without deferral the same position keeps its natural completion.
        assertEquals(TtsNavigationOutcome.Completed, harness.queue.skipNextMessage())
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun deferredPreviousMessageAtHeadReportsTheEdgeWithoutMoving() {
        val harness = startedQueue(aliceMessage("One.", id = "a"), bobMessage("Two.", id = "b"))
        val stateAtHead = harness.state
        val enqueuedBefore = harness.enqueued.size

        assertEquals(TtsNavigationOutcome.AtOlderEdge, harness.queue.skipPreviousMessage(deferAtEdge = true))

        assertEquals(stateAtHead, harness.state)
        assertEquals(enqueuedBefore, harness.enqueued.size)
    }

    @Test
    fun deferredSentenceNavigationCrossesOnlyAtRealBoundaries() {
        val harness =
            startedQueue(
                ttsMessageWithChunks(
                    senderKey = "alice",
                    senderDisplayName = "Alice",
                    preview = "One long. Two.",
                    chunks = listOf("One" to 0, "long." to 0, "Two." to 1),
                ),
            )

        // Mid-first-sentence: previous restarts the sentence within the window.
        harness.complete(0)
        assertEquals(TtsNavigationOutcome.Moved, harness.queue.skipPreviousSentence(deferAtEdge = true))
        assertEquals(0, harness.state.chunkIndex)

        // The very first chunk is a genuine older boundary.
        assertEquals(TtsNavigationOutcome.AtOlderEdge, harness.queue.skipPreviousSentence(deferAtEdge = true))
        assertEquals(0, harness.state.chunkIndex)

        // The last sentence is a genuine newer boundary.
        assertEquals(TtsNavigationOutcome.Moved, harness.queue.skipNextSentence(deferAtEdge = true))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextSentence(deferAtEdge = true))
        assertEquals(0, harness.terminalCalls)
    }

    @Test
    fun aDeferredTerminalParksOnlyAfterTheMessagesLastSentence() {
        val preview = "One. Two. Three."
        val harness = startedQueue(aliceMessage("One.", "Two.", "Three.", id = "a"))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))

        harness.complete(0)
        assertEquals(speakingTts(1, 3, 0, 1, preview, sentenceIndex = 1, sentenceCount = 3), harness.state)
        // The sentence before the last still advances normally: parking here
        // would report sentence 2 of 3 while the third one plays.
        harness.complete(1)
        assertEquals(speakingTts(2, 3, 0, 1, preview, sentenceIndex = 2, sentenceCount = 3), harness.state)

        harness.complete(2)

        // Only the real terminal parks, and parking is not completing.
        assertEquals(speakingTts(2, 3, 0, 1, preview, sentenceIndex = 2, sentenceCount = 3), harness.state)
        assertEquals(0, harness.terminalCalls)
    }

    @Test
    fun appendingBehindAParkedTerminalResumesOnTheFirstAppendedSentence() {
        val harness = startedQueue(aliceMessage("One.", id = "a"))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))
        harness.complete(0)

        val appended = harness.queue.append(listOf(bobMessage("Two.", "Three.", "Four.", id = "b")))

        // The parked chunk was already spoken, so progress moves onto the
        // arrival's FIRST sentence — its last would skip everything before it.
        assertEquals(true, appended)
        assertEquals(
            speakingTts(1, 4, 1, 2, "Two. Three. Four.", sentenceIndex = 0, sentenceCount = 3),
            harness.state,
        )
        assertEquals(listOf("Bob: Two.", "Three.", "Four."), harness.lastSpokenTexts(3))
        assertEquals(0, harness.terminalCalls)
    }

    @Test
    fun aRetainedSettlePausesAParkedTerminalAndKeepsItsCursor() {
        val harness = startedQueue(aliceMessage("One.", "Two.", id = "a"))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))
        harness.complete(0, 1)

        harness.queue.settleEdgeRequest(TtsEdgeSettlement.Retained)

        // Nothing is left to speak, so the session parks as a pause the user
        // can resume or re-tap from — never as silent playback.
        assertEquals(pausedTts(1, 2, 0, 1, "One. Two.", sentenceIndex = 1, sentenceCount = 2), harness.state)
        assertEquals(0, harness.terminalCalls)

        harness.queue.resume()

        assertEquals(speakingTts(1, 2, 0, 1, "One. Two.", sentenceIndex = 1, sentenceCount = 2), harness.state)
        assertEquals(listOf("Two."), harness.lastSpokenTexts(1))
    }

    @Test
    fun aSettleForARequestTheQueueMovedPastIsInert() {
        val harness = startedQueue(aliceMessage("One.", "Two.", id = "a"))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, harness.queue.skipNextMessage(deferAtEdge = true))
        // An undeferred tap ends the session while that request is still armed.
        assertEquals(TtsNavigationOutcome.Completed, harness.queue.skipNextMessage())
        val completed = harness.state
        val enqueuedBefore = harness.enqueued.size

        // Every reset advances the generation, so a verdict for a request the
        // queue has already moved past restarts and ends nothing.
        harness.queue.settleEdgeRequest(TtsEdgeSettlement.RestartedWindow)

        assertEquals(completed, harness.state)
        assertEquals(enqueuedBefore, harness.enqueued.size)
        assertEquals(1, harness.terminalCalls)
    }

    @Test
    fun replaceWindowWhileSpeakingLandsOnTargetAndKeepsAnnouncementIdentity() {
        val harness = startedQueue(bobMessage("Beta.", id = "b"), carolMessage("Gamma.", id = "c"))

        val replaced =
            harness.replaceWith(
                "a",
                TtsWindowSentenceTarget.First,
                aliceMessage("Alpha.", id = "a"),
                bobMessage("Beta.", id = "b"),
                carolMessage("Gamma.", id = "c"),
            )

        assertEquals(true, replaced)
        assertEquals(speakingTts(0, 3, 0, 3, "Alpha.", messageProgressGeneration = 2L), harness.state)
        // Same contract as message navigation: the engine restarts at the
        // target and each sender change announces afresh.
        assertEquals(listOf("Alice: Alpha.", "Bob: Beta.", "Carol: Gamma."), harness.lastSpokenTexts(3))
    }

    @Test
    fun replaceWindowWhilePausedMovesTheCursorAndAnnouncesOnResume() {
        val harness = startedQueue(bobMessage("Beta.", id = "b"), carolMessage("Gamma.", id = "c"))
        harness.queue.pause()
        val enqueuedBefore = harness.enqueued.size

        val replaced =
            harness.replaceWith(
                "a",
                TtsWindowSentenceTarget.First,
                aliceMessage("Alpha.", id = "a"),
                bobMessage("Beta.", id = "b"),
                carolMessage("Gamma.", id = "c"),
            )

        assertEquals(true, replaced)
        assertEquals(pausedTts(0, 3, 0, 3, "Alpha.", messageProgressGeneration = 2L), harness.state)
        assertEquals(enqueuedBefore, harness.enqueued.size)

        harness.queue.resume()

        assertEquals(speakingTts(0, 3, 0, 3, "Alpha.", messageProgressGeneration = 2L), harness.state)
        assertEquals("Alice: Alpha.", harness.lastSpokenTexts(3).first())
    }

    @Test
    fun replaceWindowLastSentenceTargetLandsOnTheTargetsLastSentence() {
        val a = aliceMessage("Alpha.", id = "a")
        val b = bobMessage("Beta one.", "Beta two.", id = "b")
        val harness = startedQueue(a, b)

        val replaced = harness.replaceWith("b", TtsWindowSentenceTarget.Last, a, b)

        assertEquals(true, replaced)
        assertEquals(
            speakingTts(
                2,
                3,
                1,
                2,
                "Beta one. Beta two.",
                sentenceIndex = 1,
                sentenceCount = 2,
                messageProgressGeneration = 2L,
            ),
            harness.state,
        )
        assertEquals("Bob: Beta two.", harness.lastSpokenText)
    }

    @Test
    fun replaceWindowRefusesAWindowMissingTheTarget() {
        val harness = startedQueue(aliceMessage("One.", id = "a"))
        val stateBefore = harness.state

        val replaced = harness.replaceWith("missing", TtsWindowSentenceTarget.First, bobMessage("Two.", id = "b"))

        assertEquals(false, replaced)
        assertEquals(stateBefore, harness.state)
    }

    @Test
    fun appendDropsMessagesAlreadyInTheWindow() {
        val harness = startedQueue(aliceMessage("One.", id = "a"), bobMessage("Two.", id = "b"))

        val appended = harness.queue.append(listOf(bobMessage("Two.", id = "b"), carolMessage("Three.", id = "c")))

        assertEquals(true, appended)
        assertEquals(3, harness.state.messageCount)
        assertEquals("Carol: Three.", harness.lastSpokenText)

        val duplicateOnly = harness.queue.append(listOf(carolMessage("Three.", id = "c")))

        assertEquals(false, duplicateOnly)
        assertEquals(3, harness.state.messageCount)
    }
}
