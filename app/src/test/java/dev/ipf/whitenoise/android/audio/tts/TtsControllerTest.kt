package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.audio.heldUntilReleased
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@Suppress("LargeClass") // Controller lifecycle, focus, and seek cases share one fake engine/focus harness.
class TtsControllerTest {
    /** Chronologically newer retained rows must never override the fresh request's authoritative roster. */
    @Test
    fun olderHistoryAndRenderedSeekUseTheFreshRosterInBothDirections() {
        for ((previous, resolved) in listOf(2 to 3, 3 to 2)) {
            for (renderedSeek in listOf(false, true)) {
                val h = ControllerHarness()
                val retained =
                    aliceEntry(text = "Retained.", id = "new", memberCount = previous).copy(timelineAt = 2uL)
                val incoming =
                    retained.copy(
                        text = "Older.",
                        messageIdHex = "old",
                        timelineAt = 1uL,
                        conversationMemberCount = resolved,
                    )
                assertTrue(h.controller.speak(listOf(retained), Locale.US))
                h.engine.start(0)
                val first = h.engine.spoken.size
                val installed =
                    if (renderedSeek) {
                        h.controller.installSeekTarget(incoming, 0, h.state.sessionId, incoming.projectionId)
                    } else {
                        h.controller.extendReadAloudWindow(
                            TtsHistoryDirection.Older,
                            listOf(incoming),
                            "old",
                            TtsWindowSentenceTarget.First,
                        )
                    }
                assertTrue(installed)
                assertEquals(listOf("old", "new"), h.controller.queuedMessageIds())
                assertEquals(if (resolved == 2) "Older." else "Alice: Older.", h.engine.spoken[first].text)
                h.controller.stop()
            }
        }
    }

    /** Actual engine starts, rather than queued utterances, own two-member navigation context. */
    @Test
    fun twoMemberNavigationReceivesTheStartedSpeakerFromTheEngineAdapter() {
        val h = ControllerHarness()
        val entries =
            listOf(
                aliceEntry(text = "First.", id = "a1", memberCount = 2),
                aliceEntry(text = "Second.", id = "a2", memberCount = 2),
                bobEntry(text = "Reply.", id = "b1", memberCount = 2),
            )
        assertTrue(h.controller.speak(entries, Locale.US))
        assertEquals(listOf("First.", "Second.", "Bob: Reply."), h.engine.spokenTexts())
        h.engine.start(0)
        var first = h.engine.spoken.size
        h.controller.skipNextMessage()
        assertEquals("Second.", h.engine.spoken[first].text)
        h.engine.start(first)
        first = h.engine.spoken.size
        h.controller.skipNextMessage()
        assertEquals("Bob: Reply.", h.engine.spoken[first].text)
        h.engine.start(first)
        h.controller.pause()
        first = h.engine.spoken.size
        h.controller.resume()
        assertEquals("Reply.", h.engine.spoken[first].text)
        h.controller.stop()
    }

    /** A document replaces message playback; blank or unavailable starts preserve the current queue. */
    @Test
    fun attachmentStartReplacesTheQueueAndRejectsBlankOrUnavailableSpeech() {
        val engine = FakeSessionEngine()
        val controller = unattachedController()
        val document =
            aliceEntry(text = "Document body.", id = "attachment:m1:0").copy(
                attachmentDisplayName = "private-notes.txt",
                projectionId = "document-projection",
                spokenTextSpans = listOf(TtsSpokenTextSpan(TtsTextRange(0, 14), TtsVisibleTextSpan("body", 0, 14))),
            )
        assertFalse(controller.speak(listOf(document), Locale.US))
        controller.attachEngine(engine)
        assertTrue(controller.speak(listOf(bobEntry("A message.")), Locale.US))
        val previousSession = controller.state.value.sessionId
        assertTrue(controller.speak(listOf(document), Locale.US))
        assertEquals("Document body.", engine.lastSpokenText())
        assertTrue(controller.state.value.sessionId != previousSession)
        engine.range(index = engine.spoken.lastIndex, start = 9, end = 13)
        val state = controller.state
        assertEquals(listOf(TtsVisibleTextSpan("body", 9, 13)), state.value.passage?.visibleWord)
        val documentSession = state.value.sessionId
        assertFalse(controller.speak(listOf(document.copy(text = " ")), Locale.US))
        assertEquals(documentSession, state.value.sessionId)
        assertEquals("attachment:m1:0", state.value.passage?.messageIdHex)
    }

    @Test
    fun projectedMappingsSurviveChunkingAndEngineRangeCallbacks() {
        val h = ControllerHarness()
        val entry =
            aliceEntry(text = "Hello world.", id = "m1").copy(
                spokenTextSpans = listOf(TtsSpokenTextSpan(TtsTextRange(0, 11), TtsVisibleTextSpan("b0/n0", 0, 11))),
                projectionId = "projection-m1",
                timelineAt = 42uL,
            )

        assertTrue(h.controller.speak(listOf(entry), Locale.US))
        assertEquals(TtsPassage("m1", 0, "projection-m1", timelineAt = 42uL), h.state.passage)

        h.engine.range(index = 0, start = 13, end = 18)
        val expectedWord =
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = "projection-m1",
                timelineAt = 42uL,
                visibleWord = listOf(TtsVisibleTextSpan("b0/n0", 6, 11)),
            )
        assertEquals(expectedWord, h.state.passage)

        h.engine.stopped(index = 0)
        val stopped = h.pausedState
        assertEquals(TtsError.Synthesis, stopped.error)
        assertEquals(expectedWord, stopped.passage)
        assertFalse(h.controller.listensForNoisyRoute)
    }

    @Test
    fun projectedMappingsWithLeadingWhitespacePublishExactVisibleWord() {
        val h = ControllerHarness()
        val entry =
            aliceEntry(text = "  Hello world.  ", id = "m1").copy(
                spokenTextSpans = listOf(TtsSpokenTextSpan(TtsTextRange(2, 13), TtsVisibleTextSpan("b0/n0", 0, 11))),
                projectionId = "projection-m1",
            )

        assertTrue(h.controller.speak(listOf(entry), Locale.US))
        assertEquals("Alice: Hello world.", h.engine.spokenTexts().single())

        h.engine.range(index = 0, start = 13, end = 18)

        assertEquals(
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = "projection-m1",
                visibleWord = listOf(TtsVisibleTextSpan("b0/n0", 6, 11)),
            ),
            h.state.passage,
        )
    }

    @Test
    fun speakChunksTextAndAdvancesFromEngineCallbacks() {
        val h = ControllerHarness()

        assertTrue(h.controller.speak("First sentence. Second sentence.", Locale.US))

        assertEquals(1, h.focus.acquires)
        assertEquals(Locale.US, h.engine.locale)
        assertEquals(listOf("First sentence.", "Second sentence."), h.engine.spokenTexts())
        assertEquals(
            speakingTts(0, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 0, sentenceCount = 2),
            h.state,
        )

        h.engine.complete(0)
        assertEquals(
            speakingTts(1, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 1, sentenceCount = 2),
            h.state,
        )
        h.engine.complete(1)
        assertEquals(
            idleTts(2, 2, 1, 1, "First sentence. Second sentence.", sentenceIndex = 2, sentenceCount = 2),
            h.state,
        )
        assertEquals(1, h.focus.releases)
    }

    @Test
    fun speakableEntryTextIsAlsoTheTransportPreview() {
        val h = ControllerHarness()
        val projectedText = "Status. This is important."

        assertTrue(h.controller.speak(listOf(aliceEntry(projectedText)), Locale.US))

        assertEquals(projectedText, h.speakingState.messagePreview)
        assertEquals(listOf("Alice: Status.", "This is important."), h.engine.spokenTexts())
    }

    @Test
    fun speakStartsNewQueueAtRequestedSentence() {
        val h = ControllerHarness()
        val text = "First. Second. Third."

        assertTrue(h.controller.speak(entries = listOf(aliceEntry(text)), locale = Locale.US, startSentenceIndex = 1))

        assertEquals(listOf("Alice: Second.", "Third."), h.engine.spokenTexts())
        assertEquals(speakingTts(1, 3, 0, 1, text, sentenceIndex = 1, sentenceCount = 3), h.state)
    }

    @Test
    fun focusLossPausesAndResumeRestartsTheCurrentChunk() {
        val h = ControllerHarness()
        h.controller.speak("First. Second.", Locale.US)
        h.engine.complete(0)

        h.focus.loseFocus()

        assertEquals(pausedTts(1, 2, 0, 1, "First. Second.", sentenceIndex = 1, sentenceCount = 2), h.state)
        assertEquals(1, h.focus.releases)

        h.controller.resume()

        assertEquals(2, h.focus.acquires)
        assertEquals(speakingTts(1, 2, 0, 1, "First. Second.", sentenceIndex = 1, sentenceCount = 2), h.state)
        assertEquals("Second.", h.engine.lastSpokenText())
    }

    @Test
    fun pausedNavigationRepositionsWithoutFocusOrSpeechUntilPlay() {
        val h = ControllerHarness()
        h.controller.speak(listOf(aliceEntry("First."), bobEntry("Second. Third.")), Locale.US)
        h.controller.pause()
        val spokenBeforeNavigation = h.engine.spoken.size

        h.controller.skipNextMessage()
        h.controller.skipNextSentence()

        assertEquals(1, h.focus.acquires)
        assertEquals(spokenBeforeNavigation, h.engine.spoken.size)
        assertEquals(pausedTts(2, 3, 1, 2, "Second. Third.", sentenceIndex = 1, sentenceCount = 2), h.state)

        h.controller.resume()

        assertEquals(2, h.focus.acquires)
        assertEquals(speakingTts(2, 3, 1, 2, "Second. Third.", sentenceIndex = 1, sentenceCount = 2), h.state)
        assertEquals("Bob: Third.", h.engine.lastSpokenText())
    }

    @Test
    fun pausedSeekRepositionsAndResumesThroughAudioFocus() {
        val h = ControllerHarness()
        h.controller.speak(
            listOf(aliceEntry(text = "First.", id = "m1"), bobEntry(text = "Second. Third.", id = "m2")),
            Locale.US,
        )
        h.controller.pause()

        assertEquals(TtsSeekResult.RepositionedAcrossMessages, h.controller.seekToSentence("m2", 1))

        assertEquals(2, h.focus.acquires)
        assertTrue(h.state is TtsState.Speaking)
        assertEquals(1, h.state.sentenceIndexWithinMessage)
        assertEquals("Bob: Third.", h.engine.lastSpokenText())
    }

    @Test
    fun pausedSeekLeavesCursorUnchangedWhenAudioFocusIsDenied() {
        val h = ControllerHarness(focus = FakeSessionFocus(ArrayDeque(listOf(true, false))))
        h.controller.speak(listOf(aliceEntry(text = "First. Second.", id = "m1")), Locale.US)
        h.controller.pause()
        val pausedBeforeSeek = h.state as TtsState.Paused
        val spokenBeforeSeek = h.engine.spoken.size

        assertEquals(TtsSeekResult.SessionInactive, h.controller.seekToSentence("m1", 1))

        assertEquals(pausedBeforeSeek.copy(error = TtsError.AudioFocusDenied), h.state)
        assertEquals(spokenBeforeSeek, h.engine.spoken.size)
    }

    /** Denied audio focus on resume surfaces a recoverable paused error, keeps mapped passage, and clears on retry. */
    @Test
    fun resumeFocusDenialSurfacesRecoverablePausedErrorAndRecoversWhenFocusReturns() {
        val h = ControllerHarness(focus = FakeSessionFocus(ArrayDeque(listOf(true, false, true))))
        val text = "First. Second."
        val entry =
            aliceEntry(text = text, id = "m1").copy(
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(
                            spoken = TtsTextRange(0, text.length),
                            visible = TtsVisibleTextSpan("b0/n0", 0, text.length),
                        ),
                    ),
                projectionId = "projection-m1",
            )
        h.controller.speak(listOf(entry), Locale.US)
        // "Alice: First." -> body word "First" spans [7, 12).
        h.engine.range(index = 0, start = 7, end = 12)
        h.controller.pause()
        val pausedPassage = h.state.passage
        assertTrue(pausedPassage?.visibleWord?.isNotEmpty() == true)
        val sessionId = h.state.sessionId

        h.controller.resume()

        val denied = h.pausedState
        assertEquals(TtsError.AudioFocusDenied, denied.error)
        assertEquals(TtsStartFailure.AudioFocusDenied, h.controller.lastStartFailure)
        assertEquals(sessionId, denied.sessionId)
        assertEquals(pausedPassage, denied.passage)
        assertEquals(listOf("m1"), h.controller.queuedMessageIds())
        assertFalse(h.controller.listensForNoisyRoute)

        h.controller.resume()

        assertTrue(h.state is TtsState.Speaking)
        assertEquals(TtsStartFailure.None, h.controller.lastStartFailure)
        assertEquals(sessionId, h.state.sessionId)
        assertEquals(3, h.focus.acquires)
        assertTrue(h.controller.listensForNoisyRoute)
    }

    /** Synthesis failures and unexpected engine stops both disarm the headphone-disconnect listener. */
    @Test
    fun synthesisFailureAndUnexpectedStopDisarmNoisyRouteListener() {
        val h = ControllerHarness()

        assertTrue(h.controller.speak("First.", Locale.US))
        assertTrue(h.controller.listensForNoisyRoute)
        h.engine.fail(0, TextToSpeech.ERROR_SYNTHESIS)
        assertTrue(h.state is TtsState.Paused)
        assertFalse(h.controller.listensForNoisyRoute)
        assertEquals(1, h.focus.releases)

        h.controller.resume()
        assertTrue(h.controller.listensForNoisyRoute)
        h.engine.stopped(1)
        assertTrue(h.state is TtsState.Paused)
        assertFalse(h.controller.listensForNoisyRoute)
        assertEquals(2, h.focus.releases)
    }

    @Test
    fun preparedLocaleDriftRestoresThePreviousQueuesAudioFocus() =
        runTest {
            val h =
                ControllerHarness(
                    engine =
                        FakeSessionEngine(
                            scriptedEffectiveLocales = ArrayDeque(listOf(Locale.US, Locale.US, Locale.US, Locale.UK)),
                        ),
                )
            assertTrue(h.controller.speak("Existing queue.", Locale.US))

            assertFalse(h.controller.speakAsync(listOf(TtsSpeakableEntry("", "", "Replacement.")), Locale.US) { true })

            assertEquals(3, h.focus.acquires)
            assertEquals(2, h.focus.releases)
            assertEquals(TtsStartFailure.UnsupportedLanguage, h.controller.lastStartFailure)
        }

    @Test
    fun sentenceNavigationDelegatesWhileSpeaking() {
        val h = ControllerHarness()
        h.controller.speak("First. Second. Third.", Locale.US)

        h.controller.skipNextSentence()

        assertEquals(speakingTts(1, 3, 0, 1, "First. Second. Third.", sentenceIndex = 1, sentenceCount = 3), h.state)
        assertEquals(listOf("Second.", "Third."), h.engine.lastSpokenTexts(2))

        h.controller.skipPreviousSentence()

        assertEquals(
            speakingTts(
                0,
                3,
                0,
                1,
                "First. Second. Third.",
                sentenceIndex = 0,
                sentenceCount = 3,
                messageProgressFraction = 1f / 3f,
            ),
            h.state,
        )
        assertEquals(listOf("First.", "Second.", "Third."), h.engine.lastSpokenTexts(3))
    }

    @Test
    fun messageNavigationDelegatesWhileSpeaking() {
        val h = ControllerHarness()
        h.controller.speak(listOf(aliceEntry("First."), bobEntry("Second.")), Locale.US)

        h.controller.skipNextMessage()

        assertEquals(speakingTts(1, 2, 1, 2, "Second."), h.state)
        assertEquals("Bob: Second.", h.engine.lastSpokenText())

        h.controller.skipPreviousMessage()

        assertEquals(speakingTts(0, 2, 0, 2, "First."), h.state)
        assertEquals("Alice: First.", h.engine.lastSpokenTexts(2).first())
    }

    @Test
    fun navigationWhileIdleDoesNotAcquireFocusOrSubmitSpeech() {
        val h = ControllerHarness()

        h.controller.skipNextSentence()
        h.controller.skipPreviousSentence()
        h.controller.skipNextMessage()
        h.controller.skipPreviousMessage()

        assertTrue(h.state is TtsState.Idle)
        assertTrue(h.engine.spoken.isEmpty())
        assertEquals(0, h.focus.acquires)
    }

    @Test
    fun engineFailureReleasesFocusAndResumeReacquiresItWithoutReplacingTheSession() {
        val h = ControllerHarness()
        h.controller.speak("One. Two.", Locale.US)
        val session = h.state.sessionId
        h.engine.fail(1, TextToSpeech.ERROR_SYNTHESIS)
        assertEquals(1, h.focus.releases)
        assertEquals(0, h.state.chunkIndex)

        h.controller.resume()

        assertEquals(2, h.focus.acquires)
        assertEquals(session, h.state.sessionId)
        assertTrue(h.state is TtsState.Speaking)
        assertEquals(listOf("One.", "Two."), h.engine.lastSpokenTexts(2))
    }

    @Test
    fun networkCallbackStopsPlaybackAndReleasesFocus() {
        val h = ControllerHarness()
        h.controller.speak("One.", Locale.US)

        h.engine.fail(0, TextToSpeech.ERROR_NETWORK)

        assertEquals(
            pausedTts(0, 1, 0, 1, "One.", sentenceIndex = 0, sentenceCount = 1).copy(error = TtsError.Network),
            h.state,
        )
        assertEquals(1, h.focus.releases)
    }

    @Test
    fun ownerSurrenderPausesAtTheRetainedPosition() {
        val h = ControllerHarness()
        h.controller.speak("One. Two.", Locale.US)
        h.engine.complete(0)

        // Another app took playback over (permanent focus loss): the session
        // pauses at its retained position instead of being destroyed (#1484).
        h.focus.surrender()

        assertEquals(1, h.pausedState.chunkIndex)
        assertEquals(1, h.focus.releases)

        // The retained session resumes exactly where the interruption left it.
        h.controller.resume()
        assertEquals(1, h.speakingState.chunkIndex)
    }

    @Test
    fun explicitStopCancelsEngineQueueAndReleasesFocus() {
        val h = ControllerHarness()
        h.controller.speak("One. Two.", Locale.US)

        h.controller.stop()

        assertTrue(h.state is TtsState.Idle)
        assertEquals(1, h.focus.releases)
        assertEquals(2, h.engine.stopCalls)
    }

    @Test
    fun unavailableEngineOrBlankTextDoesNotAcquireFocus() {
        val focus = FakeSessionFocus()
        val controller = unattachedController(focus)

        assertFalse(controller.speak("message", Locale.US))
        controller.attachEngine(FakeSessionEngine())
        assertFalse(controller.speak("   ", Locale.US))

        assertEquals(0, focus.acquires)
    }

    @Test
    fun unsupportedLocaleDoesNotStartPlaybackAndReleasesFocus() {
        val h = ControllerHarness(engine = FakeSessionEngine(languageResult = TextToSpeech.LANG_NOT_SUPPORTED))

        assertFalse(h.controller.speak("One.", Locale.US))

        assertTrue(h.engine.spoken.isEmpty())
        assertEquals(errorTts(TtsError.Synthesis, 0, 1, 0, 1, "One.", messageProgressGeneration = 0L), h.state)
        assertEquals(1, h.focus.acquires)
        assertEquals(1, h.focus.releases)
    }

    @Test
    fun staleCallbacksFromAReplacedEngineCannotMutateTheNewQueue() {
        val h = ControllerHarness()
        val secondEngine = FakeSessionEngine()
        h.controller.speak("Old one. Old two.", Locale.US)
        val staleCompletion = h.engine.completionCallback
        val staleError = h.engine.errorCallback
        val staleRange = h.engine.rangeCallback
        val staleStop = h.engine.stopCallback
        val staleId = h.engine.spoken[0].utteranceId

        h.controller.attachEngine(secondEngine)
        h.controller.speak("New one. New two.", Locale.US)
        staleCompletion?.invoke(staleId)
        staleError?.invoke(staleId, TextToSpeech.ERROR_SYNTHESIS)
        staleRange?.invoke(staleId, 0, 3, 0)
        staleStop?.invoke(staleId, true)

        assertEquals(
            speakingTts(
                0,
                2,
                0,
                1,
                "New one. New two.",
                sentenceIndex = 0,
                sentenceCount = 2,
                messageProgressGeneration = 2L,
            ).copy(sessionId = 1L),
            h.state,
        )
        assertEquals(listOf("New one.", "New two."), secondEngine.spokenTexts())
    }

    @Test
    fun speechRateIsReReadAtEverySentenceBoundary() {
        var rate = 1.0f
        val h = ControllerHarness(speechRate = { rate })

        assertTrue(h.controller.speak("First sentence. Second sentence.", Locale.US))
        rate = 1.5f
        h.controller.onSpeechRateChanged()

        // The current sentence keeps its rate; nothing is re-queued yet.
        assertEquals(1.0f, h.engine.appliedRates.last())

        h.engine.complete(0)

        // At the boundary the remaining chunks re-queue with the new rate.
        assertEquals(1.5f, h.engine.appliedRates.last())
        assertEquals("Second sentence.", h.engine.lastSpokenText())
        assertEquals(
            speakingTts(1, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 1, sentenceCount = 2),
            h.state,
        )
    }

    /** Lookahead batch submission reads speechRate once per batch instead of once per chunk. */
    @Test
    fun speechRateIsReadOncePerLookaheadBatchOnStart() {
        var rateReads = 0
        val h =
            ControllerHarness(
                speechRate = {
                    rateReads += 1
                    1.5f
                },
            )

        assertTrue(h.controller.speak("One. Two. Three. Four. Five.", Locale.US))

        assertEquals(3, h.engine.spoken.size)
        assertEquals(1, rateReads)
        assertEquals(listOf(1.5f, 1.5f, 1.5f), h.engine.appliedRates)
    }

    @Test
    fun remainingTimeEstimateAdoptsTheRequeuedRateAtTheSentenceBoundary() {
        var requestedRate = 1f
        val accelerated = ControllerHarness(maxChunkLength = 500, speechRate = { requestedRate })
        val sentence = List(80) { "word" }.joinToString(" ") + "."
        val text = "$sentence $sentence"
        assertTrue(accelerated.controller.speak(text, Locale.US))
        accelerated.engine.start(0)
        val beforeRateChange = requireNotNull(accelerated.controller.estimatedMessageRemainingSeconds())

        requestedRate = 2f
        accelerated.controller.onSpeechRateChanged()
        assertEquals(
            "the audible sentence must retain its original rate until the boundary",
            beforeRateChange,
            accelerated.controller.estimatedMessageRemainingSeconds(),
        )

        accelerated.engine.complete(0)
        assertEquals(2f, accelerated.engine.appliedRates.last())
        accelerated.engine.start(accelerated.engine.spoken.lastIndex)
        val acceleratedBoundaryEstimate = requireNotNull(accelerated.controller.estimatedMessageRemainingSeconds())

        val control = ControllerHarness(maxChunkLength = 500)
        assertTrue(control.controller.speak(text, Locale.US))
        control.engine.start(0)
        control.engine.complete(0)
        control.engine.start(control.engine.spoken.lastIndex)
        val controlBoundaryEstimate = requireNotNull(control.controller.estimatedMessageRemainingSeconds())

        assertTrue(
            "the estimate must adopt the faster rate applied to the requeued sentence",
            acceleratedBoundaryEstimate < controlBoundaryEstimate,
        )
    }

    /** Remaining time stays readable under concurrent access and follows the audible utterance's rate. */
    @Test
    fun remainingTimeEstimateUsesTheControllerLockAndHoldsTheAudibleRate() {
        var rate = 1f
        var now = 0L
        val h = ControllerHarness(speechRate = { rate }, clock = { now })
        val text = List(80) { "word" }.joinToString(" ") + "."
        assertTrue(h.controller.speak(text, Locale.US))
        h.engine.start(0)
        now += 1_000L
        val initial = requireNotNull(h.controller.estimatedMessageRemainingSeconds())

        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val concurrentEstimate = AtomicReference<Int?>()
        lateinit var reader: Thread
        synchronized(h.controller) {
            reader =
                thread(start = true, name = "tts-remaining-time-reader") {
                    entered.countDown()
                    concurrentEstimate.set(h.controller.estimatedMessageRemainingSeconds())
                    returned.countDown()
                }
            entered.awaitSignal()
            assertTrue(
                "estimate must share the controller's synchronized state boundary",
                heldUntilReleased(reader, returned),
            )
        }
        returned.awaitSignal()
        reader.join()
        assertEquals(initial, concurrentEstimate.get())

        val halfway = text.length / 2
        h.engine.range(index = 0, start = halfway, end = halfway + 4)
        val progressed = requireNotNull(h.controller.estimatedMessageRemainingSeconds())
        assertTrue("progress must reduce the rendered remaining time", progressed < initial)

        // A rate change only re-queues pending chunks at the next boundary, so the
        // sentence already being spoken keeps the rate it was enqueued with.
        rate = 2f
        h.controller.onSpeechRateChanged()
        assertEquals(
            "a rate change must not shorten the estimate while the audible sentence keeps its rate",
            progressed,
            requireNotNull(h.controller.estimatedMessageRemainingSeconds()),
        )
    }

    @Test
    fun naturalPlaybackDoesNotRepeatAnUnchangedSenderAnnouncement() {
        val h = ControllerHarness()

        h.controller.speak(
            listOf(aliceEntry("First."), TtsSpeakableEntry("ALICE", "Alice", "Second.")),
            Locale.US,
        )

        assertEquals(listOf("Alice: First.", "Second."), h.engine.spokenTexts())
    }

    @Test
    fun appendExtendsAnActiveQueueAndSpeaksTheNewSentences() {
        val h = ControllerHarness()
        h.controller.speak("First. Second.", Locale.US)

        assertTrue(h.controller.appendSpeech(TtsSpeakableEntry("", "", "Third."), Locale.US))

        assertEquals(speakingTts(0, 3, 0, 2, "First. Second.", sentenceIndex = 0, sentenceCount = 2), h.state)
        assertEquals(listOf("First.", "Second.", "Third."), h.engine.spokenTexts())
        repeat(3) { h.engine.complete(it) }
        assertEquals(idleTts(3, 3, 2, 2, "Third.", sentenceIndex = 1, sentenceCount = 1), h.state)
    }

    @Test
    fun appendRejectsBlankEntryWithoutChangingActiveQueue() {
        val h = ControllerHarness()
        h.controller.speak("One.", Locale.US)
        val stateBeforeAppend = h.state

        assertFalse(h.controller.appendSpeech(bobEntry("   "), Locale.US))

        assertEquals(stateBeforeAppend, h.state)
        assertEquals(listOf("One."), h.engine.spokenTexts())
    }

    @Test
    fun everyFinalEnginePayloadStaysWithinMaxSpeechInputLength() {
        val maxLen = 30
        val displayName = "Alexandra"
        val announcementPrefix = "$displayName: "
        val longBody = "alpha beta gamma delta epsilon zeta eta theta iota"
        val h = ControllerHarness(maxChunkLength = maxLen)

        h.controller.speak(listOf(TtsSpeakableEntry("alice", "  $displayName  ", longBody)), Locale.US)
        val initialPayloads = h.engine.spokenTexts()
        assertTrue(
            "initial playback must keep every engine payload within the limit",
            initialPayloads.all { it.length <= maxLen },
        )
        assertEquals(longBody, bodyTextFromEnginePayloads(initialPayloads, displayName))
        assertTrue(initialPayloads.size > 1)
        assertTrue(initialPayloads.first().startsWith(announcementPrefix))

        h.controller.speak(
            listOf(
                TtsSpeakableEntry("alice", displayName, "First bit."),
                TtsSpeakableEntry("alice", displayName, "Second bit."),
            ),
            Locale.US,
        )
        val naturalPayloads = h.engine.spokenTexts().drop(initialPayloads.size)
        assertEquals(listOf("$displayName: First bit.", "Second bit."), naturalPayloads)

        h.controller.speak(
            listOf(
                TtsSpeakableEntry("alice", displayName, "Skip me."),
                TtsSpeakableEntry("alice", displayName, longBody),
            ),
            Locale.US,
        )
        val beforeJumpCount = h.engine.spoken.size
        h.controller.skipNextMessage()
        val jumpPayloads = h.engine.spokenTexts().drop(beforeJumpCount)
        assertTrue(
            "message jumps must keep every engine payload within the limit",
            jumpPayloads.all { it.length <= maxLen },
        )
        assertEquals(longBody, bodyTextFromEnginePayloads(jumpPayloads, displayName))
        assertTrue(jumpPayloads.first().startsWith(announcementPrefix))
    }

    @Test
    fun historyWindowExtensionIgnoresTheAutoReadCapAndEvictsAtItsOwnBound() {
        val h = ControllerHarness()
        val initial = (1..55).map { entryWithId("m%02d".format(it)) }
        assertTrue(h.controller.speak(initial, Locale.US))
        assertEquals(TTS_AUTO_READ_MAX_MESSAGES, h.controller.queuedMessageIds().size)

        val newer = (51..65).map { entryWithId("m%02d".format(it)) }
        val extended =
            h.controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Newer,
                entries = newer,
                targetMessageIdHex = "m51",
                targetSentence = TtsWindowSentenceTarget.First,
            )

        assertTrue(extended)
        // 50 + 15 exceeds the history bound, so the oldest head evicts — the
        // deliberate session is capped by eviction, never by the auto-read cap.
        assertEquals(TTS_HISTORY_WINDOW_MAX_MESSAGES, h.controller.queuedMessageIds().size)
        assertEquals("m06", h.controller.queuedMessageIds().first())
        assertEquals("m65", h.controller.queuedMessageIds().last())
        assertEquals(45, h.speakingState.messageIndex)
        assertEquals("Text m51.", h.speakingState.messagePreview)
    }

    @Test
    fun historyWindowExtensionRefusesWhenNoSessionIsActive() {
        val h = ControllerHarness()

        assertFalse(
            h.controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Older,
                entries = listOf(entryWithId("m1")),
                targetMessageIdHex = "m1",
                targetSentence = TtsWindowSentenceTarget.First,
            ),
        )
    }

    @Test
    fun historyWindowExtensionRefusesAnEmptyExtensionInsteadOfMovingTheCursor() {
        val h = ControllerHarness()
        assertTrue(h.controller.speak(listOf(entryWithId("m1"), entryWithId("m2")), Locale.US))
        h.controller.skipNextMessage()
        val stateBefore = h.state
        val spokenBefore = h.engine.spoken.size

        // Nothing in the page projected to speech, so the extension is empty
        // while its target is already queued.
        assertFalse(
            h.controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Older,
                entries = listOf(aliceEntry(text = "   ", id = "m1")),
                targetMessageIdHex = "m1",
                targetSentence = TtsWindowSentenceTarget.First,
            ),
        )

        assertEquals(listOf("m1", "m2"), h.controller.queuedMessageIds())
        assertEquals(stateBefore, h.state)
        assertEquals(spokenBefore, h.engine.spoken.size)
    }

    @Test
    fun deferredMessageNavigationReportsEdgesThroughTheController() {
        val h = ControllerHarness()
        h.controller.speak(listOf(entryWithId("m1")), Locale.US)

        assertEquals(TtsNavigationOutcome.AtOlderEdge, h.controller.skipPreviousMessage(deferAtEdge = true))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, h.controller.skipNextMessage(deferAtEdge = true))
        assertTrue(h.state is TtsState.Speaking)

        h.controller.stop()

        assertEquals(TtsNavigationOutcome.Inactive, h.controller.skipNextMessage(deferAtEdge = true))
    }

    @Test
    fun appendNeverResurrectsAnIdleSession() {
        val h = ControllerHarness()

        assertFalse(h.controller.appendSpeech(TtsSpeakableEntry("", "", "Orphan."), Locale.US))
        assertTrue(h.engine.spoken.isEmpty())
    }

    private fun unattachedController(focus: FakeSessionFocus = FakeSessionFocus()) =
        TtsController(
            audioFocus = focus,
            maxChunkLength = 4_000,
        )

    private fun aliceEntry(
        text: String,
        id: String = "",
        memberCount: Int? = null,
    ): TtsSpeakableEntry =
        TtsSpeakableEntry(
            senderKey = "alice",
            senderDisplayName = "Alice",
            text = text,
            messageIdHex = id,
            conversationMemberCount = memberCount,
        )

    private fun bobEntry(
        text: String,
        id: String = "",
        memberCount: Int? = null,
    ): TtsSpeakableEntry =
        TtsSpeakableEntry(
            senderKey = "bob",
            senderDisplayName = "Bob",
            text = text,
            messageIdHex = id,
            conversationMemberCount = memberCount,
        )

    private fun entryWithId(id: String): TtsSpeakableEntry = aliceEntry(text = "Text $id.", id = id)

    private fun bodyTextFromEnginePayloads(
        payloads: List<String>,
        displayName: String,
    ): String {
        val prefix = "$displayName: "
        return payloads.joinToString(" ") { payload ->
            if (payload.startsWith(prefix)) payload.removePrefix(prefix) else payload
        }
    }
}
