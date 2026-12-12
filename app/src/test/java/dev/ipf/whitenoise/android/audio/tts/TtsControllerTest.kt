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
                val engine = FakeTtsSpeechEngine()
                val controller = controllerWithTestClock()
                controller.attachEngine(engine)
                val retained =
                    TtsSpeakableEntry(
                        "alice",
                        "Alice",
                        "Retained.",
                        messageIdHex = "new",
                        timelineAt = 2uL,
                        conversationMemberCount = previous,
                    )
                val incoming =
                    retained.copy(
                        text = "Older.",
                        messageIdHex = "old",
                        timelineAt = 1uL,
                        conversationMemberCount = resolved,
                    )
                assertTrue(controller.speak(listOf(retained), Locale.US))
                engine.start(0)
                val first = engine.spoken.size
                val installed =
                    if (renderedSeek) {
                        controller.installSeekTarget(
                            incoming,
                            0,
                            controller.state.value.sessionId,
                            incoming.projectionId,
                        )
                    } else {
                        controller.extendReadAloudWindow(
                            TtsHistoryDirection.Older,
                            listOf(incoming),
                            "old",
                            TtsWindowSentenceTarget.First,
                        )
                    }
                assertTrue(installed)
                assertEquals(listOf("old", "new"), controller.queuedMessageIds())
                assertEquals(if (resolved == 2) "Older." else "Alice: Older.", engine.spoken[first].text)
                controller.stop()
            }
        }
    }

    /** Actual engine starts, rather than queued utterances, own two-member navigation context. */
    @Test
    fun twoMemberNavigationReceivesTheStartedSpeakerFromTheEngineAdapter() {
        val engine = FakeTtsSpeechEngine()
        val controller = controllerWithTestClock()
        controller.attachEngine(engine)
        val entries =
            listOf(
                TtsSpeakableEntry("alice", "Alice", "First.", messageIdHex = "a1", conversationMemberCount = 2),
                TtsSpeakableEntry("alice", "Alice", "Second.", messageIdHex = "a2", conversationMemberCount = 2),
                TtsSpeakableEntry("bob", "Bob", "Reply.", messageIdHex = "b1", conversationMemberCount = 2),
            )
        assertTrue(controller.speak(entries, Locale.US))
        assertEquals(listOf("First.", "Second.", "Bob: Reply."), engine.spoken.map { it.text })
        engine.start(0)
        var first = engine.spoken.size
        controller.skipNextMessage()
        assertEquals("Second.", engine.spoken[first].text)
        engine.start(first)
        first = engine.spoken.size
        controller.skipNextMessage()
        assertEquals("Bob: Reply.", engine.spoken[first].text)
        engine.start(first)
        controller.pause()
        first = engine.spoken.size
        controller.resume()
        assertEquals("Reply.", engine.spoken[first].text)
        controller.stop()
    }

    /** A document replaces message playback; blank or unavailable starts preserve the current queue. */
    @Test
    fun attachmentStartReplacesTheQueueAndRejectsBlankOrUnavailableSpeech() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        val document =
            TtsSpeakableEntry(
                "alice",
                "Alice",
                "Document body.",
                messageIdHex = "attachment:m1:0",
                attachmentDisplayName = "private-notes.txt",
                projectionId = "document-projection",
                spokenTextSpans = listOf(TtsSpokenTextSpan(TtsTextRange(0, 14), TtsVisibleTextSpan("body", 0, 14))),
            )
        assertFalse(controller.speak(listOf(document), Locale.US))
        controller.attachEngine(engine)
        assertTrue(controller.speak(listOf(TtsSpeakableEntry("bob", "Bob", "A message.")), Locale.US))
        val previousSession = controller.state.value.sessionId
        assertTrue(controller.speak(listOf(document), Locale.US))
        assertEquals("Document body.", engine.spoken.last().text)
        assertTrue(controller.state.value.sessionId != previousSession)
        engine.range(index = engine.spoken.lastIndex, start = 9, end = 13)
        assertEquals(
            listOf(TtsVisibleTextSpan("body", 9, 13)),
            controller.state.value.passage
                ?.visibleWord,
        )
        val documentSession = controller.state.value.sessionId
        assertFalse(controller.speak(listOf(document.copy(text = " ")), Locale.US))
        assertEquals(documentSession, controller.state.value.sessionId)
        assertEquals(
            "attachment:m1:0",
            controller.state.value.passage
                ?.messageIdHex,
        )
    }

    @Test
    fun projectedMappingsSurviveChunkingAndEngineRangeCallbacks() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        val entry =
            TtsSpeakableEntry(
                senderKey = "alice",
                senderDisplayName = "Alice",
                text = "Hello world.",
                messageIdHex = "m1",
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(
                            TtsTextRange(0, 11),
                            TtsVisibleTextSpan("b0/n0", 0, 11),
                        ),
                    ),
                projectionId = "projection-m1",
                timelineAt = 42uL,
            )

        assertTrue(controller.speak(listOf(entry), Locale.US))
        assertEquals(
            TtsPassage("m1", 0, "projection-m1", timelineAt = 42uL),
            controller.state.value.passage,
        )

        engine.range(index = 0, start = 13, end = 18)

        assertEquals(
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = "projection-m1",
                timelineAt = 42uL,
                visibleWord = listOf(TtsVisibleTextSpan("b0/n0", 6, 11)),
            ),
            controller.state.value.passage,
        )

        engine.stopped(index = 0)
        val stopped = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, stopped.error)
        assertEquals(
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = "projection-m1",
                timelineAt = 42uL,
                visibleWord = listOf(TtsVisibleTextSpan("b0/n0", 6, 11)),
            ),
            stopped.passage,
        )
        assertFalse(controller.listensForNoisyRoute)
    }

    @Test
    fun projectedMappingsWithLeadingWhitespacePublishExactVisibleWord() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        val entry =
            TtsSpeakableEntry(
                senderKey = "alice",
                senderDisplayName = "Alice",
                text = "  Hello world.  ",
                messageIdHex = "m1",
                spokenTextSpans =
                    listOf(
                        TtsSpokenTextSpan(
                            TtsTextRange(2, 13),
                            TtsVisibleTextSpan("b0/n0", 0, 11),
                        ),
                    ),
                projectionId = "projection-m1",
            )

        assertTrue(controller.speak(listOf(entry), Locale.US))
        assertEquals("Alice: Hello world.", engine.spoken.single().text)

        engine.range(index = 0, start = 13, end = 18)

        assertEquals(
            TtsPassage(
                messageIdHex = "m1",
                sentenceIndex = 0,
                projectionId = "projection-m1",
                visibleWord = listOf(TtsVisibleTextSpan("b0/n0", 6, 11)),
            ),
            controller.state.value.passage,
        )
    }

    @Test
    fun speakChunksTextAndAdvancesFromEngineCallbacks() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)

        assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))

        assertEquals(1, focus.acquireCalls)
        assertEquals(Locale.US, engine.locale)
        assertEquals(listOf("First sentence.", "Second sentence."), engine.spoken.map { it.text })
        assertEquals(
            speakingTts(0, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 0, sentenceCount = 2),
            controller.state.value,
        )

        engine.complete(0)
        assertEquals(
            speakingTts(1, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )
        engine.complete(1)
        assertEquals(
            idleTts(2, 2, 1, 1, "First sentence. Second sentence.", sentenceIndex = 2, sentenceCount = 2),
            controller.state.value,
        )
        assertEquals(1, focus.releaseCalls)
    }

    @Test
    fun speakableEntryTextIsAlsoTheTransportPreview() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        val projectedText = "Status. This is important."

        assertTrue(
            controller.speak(
                listOf(TtsSpeakableEntry("alice", "Alice", projectedText)),
                Locale.US,
            ),
        )

        assertEquals(projectedText, (controller.state.value as TtsState.Speaking).messagePreview)
        assertEquals(
            listOf("Alice: Status.", "This is important."),
            engine.spoken.map { it.text },
        )
    }

    @Test
    fun speakStartsNewQueueAtRequestedSentence() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        val text = "First. Second. Third."

        assertTrue(
            controller.speak(
                entries = listOf(TtsSpeakableEntry("alice", "Alice", text)),
                locale = Locale.US,
                startSentenceIndex = 1,
            ),
        )

        assertEquals(listOf("Alice: Second.", "Third."), engine.spoken.map { it.text })
        assertEquals(
            speakingTts(1, 3, 0, 1, text, sentenceIndex = 1, sentenceCount = 3),
            controller.state.value,
        )
    }

    @Test
    fun focusLossPausesAndResumeRestartsTheCurrentChunk() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak("First. Second.", Locale.US)
        engine.complete(0)

        focus.loseFocus()

        assertEquals(
            pausedTts(1, 2, 0, 1, "First. Second.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )
        assertEquals(1, focus.releaseCalls)

        controller.resume()

        assertEquals(2, focus.acquireCalls)
        assertEquals(
            speakingTts(1, 2, 0, 1, "First. Second.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )
        assertEquals("Second.", engine.spoken.last().text)
    }

    @Test
    fun pausedNavigationRepositionsWithoutFocusOrSpeechUntilPlay() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", "Alice", "First."),
                TtsSpeakableEntry("bob", "Bob", "Second. Third."),
            ),
            Locale.US,
        )
        controller.pause()
        val spokenBeforeNavigation = engine.spoken.size

        controller.skipNextMessage()
        controller.skipNextSentence()

        assertEquals(1, focus.acquireCalls)
        assertEquals(spokenBeforeNavigation, engine.spoken.size)
        assertEquals(
            pausedTts(2, 3, 1, 2, "Second. Third.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )

        controller.resume()

        assertEquals(2, focus.acquireCalls)
        assertEquals(
            speakingTts(2, 3, 1, 2, "Second. Third.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )
        assertEquals("Bob: Third.", engine.spoken.last().text)
    }

    @Test
    fun pausedSeekRepositionsAndResumesThroughAudioFocus() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", "Alice", "First.", messageIdHex = "m1"),
                TtsSpeakableEntry("bob", "Bob", "Second. Third.", messageIdHex = "m2"),
            ),
            Locale.US,
        )
        controller.pause()

        assertEquals(TtsSeekResult.RepositionedAcrossMessages, controller.seekToSentence("m2", 1))

        assertEquals(2, focus.acquireCalls)
        assertTrue(controller.state.value is TtsState.Speaking)
        assertEquals(1, controller.state.value.sentenceIndexWithinMessage)
        assertEquals("Bob: Third.", engine.spoken.last().text)
    }

    @Test
    fun pausedSeekLeavesCursorUnchangedWhenAudioFocusIsDenied() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus(acquireResults = ArrayDeque(listOf(true, false)))
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak(
            listOf(TtsSpeakableEntry("alice", "Alice", "First. Second.", messageIdHex = "m1")),
            Locale.US,
        )
        controller.pause()
        val pausedBeforeSeek = controller.state.value
        val spokenBeforeSeek = engine.spoken.size

        assertEquals(TtsSeekResult.SessionInactive, controller.seekToSentence("m1", 1))

        assertEquals(pausedBeforeSeek, controller.state.value)
        assertEquals(spokenBeforeSeek, engine.spoken.size)
    }

    /** Denied audio focus on resume surfaces a recoverable paused error, keeps mapped passage, and clears on retry. */
    @Test
    fun resumeFocusDenialSurfacesRecoverablePausedErrorAndRecoversWhenFocusReturns() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus(acquireResults = ArrayDeque(listOf(true, false, true)))
        val controller = controller(focus)
        controller.attachEngine(engine)
        val text = "First. Second."
        controller.speak(
            listOf(
                TtsSpeakableEntry(
                    senderKey = "alice",
                    senderDisplayName = "Alice",
                    text = text,
                    messageIdHex = "m1",
                    spokenTextSpans =
                        listOf(
                            TtsSpokenTextSpan(
                                spoken = TtsTextRange(0, text.length),
                                visible = TtsVisibleTextSpan("b0/n0", 0, text.length),
                            ),
                        ),
                    projectionId = "projection-m1",
                ),
            ),
            Locale.US,
        )
        // "Alice: First." -> body word "First" spans [7, 12).
        engine.range(index = 0, start = 7, end = 12)
        controller.pause()
        val pausedPassage = controller.state.value.passage
        assertTrue(pausedPassage?.visibleWord?.isNotEmpty() == true)
        val sessionId = controller.state.value.sessionId

        controller.resume()

        val denied = controller.state.value as TtsState.Paused
        assertEquals(TtsError.AudioFocusDenied, denied.error)
        assertEquals(TtsStartFailure.AudioFocusDenied, controller.lastStartFailure)
        assertEquals(sessionId, denied.sessionId)
        assertEquals(pausedPassage, denied.passage)
        assertEquals(listOf("m1"), controller.queuedMessageIds())
        assertFalse(controller.listensForNoisyRoute)

        controller.resume()

        assertTrue(controller.state.value is TtsState.Speaking)
        assertEquals(TtsStartFailure.None, controller.lastStartFailure)
        assertEquals(sessionId, controller.state.value.sessionId)
        assertEquals(3, focus.acquireCalls)
        assertTrue(controller.listensForNoisyRoute)
    }

    /** Synthesis failures and unexpected engine stops both disarm the headphone-disconnect listener. */
    @Test
    fun synthesisFailureAndUnexpectedStopDisarmNoisyRouteListener() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)

        assertTrue(controller.speak("First.", Locale.US))
        assertTrue(controller.listensForNoisyRoute)
        engine.fail(0, TextToSpeech.ERROR_SYNTHESIS)
        assertTrue(controller.state.value is TtsState.Paused)
        assertFalse(controller.listensForNoisyRoute)
        assertEquals(1, focus.releaseCalls)

        controller.resume()
        assertTrue(controller.listensForNoisyRoute)
        engine.stopped(1)
        assertTrue(controller.state.value is TtsState.Paused)
        assertFalse(controller.listensForNoisyRoute)
        assertEquals(2, focus.releaseCalls)
    }

    @Test
    fun preparedLocaleDriftRestoresThePreviousQueuesAudioFocus() =
        runTest {
            val focus = FakeTtsAudioFocus()
            val engine =
                FakeTtsSpeechEngine(
                    effectiveLocales = ArrayDeque(listOf(Locale.US, Locale.US, Locale.US, Locale.UK)),
                )
            val controller = controller(focus)
            controller.attachEngine(engine)
            assertTrue(controller.speak("Existing queue.", Locale.US))

            assertFalse(
                controller.speakAsync(listOf(TtsSpeakableEntry("", "", "Replacement.")), Locale.US) { true },
            )

            assertEquals(3, focus.acquireCalls)
            assertEquals(2, focus.releaseCalls)
            assertEquals(TtsStartFailure.UnsupportedLanguage, controller.lastStartFailure)
        }

    @Test
    fun sentenceNavigationDelegatesWhileSpeaking() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        controller.speak("First. Second. Third.", Locale.US)

        controller.skipNextSentence()

        assertEquals(
            speakingTts(1, 3, 0, 1, "First. Second. Third.", sentenceIndex = 1, sentenceCount = 3),
            controller.state.value,
        )
        assertEquals(listOf("Second.", "Third."), engine.spoken.takeLast(2).map { it.text })

        controller.skipPreviousSentence()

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
            controller.state.value,
        )
        assertEquals(listOf("First.", "Second.", "Third."), engine.spoken.takeLast(3).map { it.text })
    }

    @Test
    fun messageNavigationDelegatesWhileSpeaking() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", "Alice", "First."),
                TtsSpeakableEntry("bob", "Bob", "Second."),
            ),
            Locale.US,
        )

        controller.skipNextMessage()

        assertEquals(speakingTts(1, 2, 1, 2, "Second."), controller.state.value)
        assertEquals("Bob: Second.", engine.spoken.last().text)

        controller.skipPreviousMessage()

        assertEquals(speakingTts(0, 2, 0, 2, "First."), controller.state.value)
        assertEquals(
            "Alice: First.",
            engine.spoken
                .takeLast(2)
                .first()
                .text,
        )
    }

    @Test
    fun navigationWhileIdleDoesNotAcquireFocusOrSubmitSpeech() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)

        controller.skipNextSentence()
        controller.skipPreviousSentence()
        controller.skipNextMessage()
        controller.skipPreviousMessage()

        assertTrue(controller.state.value is TtsState.Idle)
        assertTrue(engine.spoken.isEmpty())
        assertEquals(0, focus.acquireCalls)
    }

    @Test
    fun engineFailureReleasesFocusAndResumeReacquiresItWithoutReplacingTheSession() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak("One. Two.", Locale.US)
        val session = controller.state.value.sessionId
        engine.fail(1, TextToSpeech.ERROR_SYNTHESIS)
        assertEquals(1, focus.releaseCalls)
        assertEquals(0, controller.state.value.chunkIndex)

        controller.resume()

        assertEquals(2, focus.acquireCalls)
        assertEquals(session, controller.state.value.sessionId)
        assertTrue(controller.state.value is TtsState.Speaking)
        assertEquals(listOf("One.", "Two."), engine.spoken.takeLast(2).map { it.text })
    }

    @Test
    fun networkCallbackStopsPlaybackAndReleasesFocus() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak("One.", Locale.US)

        engine.fail(0, TextToSpeech.ERROR_NETWORK)

        assertEquals(
            pausedTts(0, 1, 0, 1, "One.", sentenceIndex = 0, sentenceCount = 1).copy(
                error = TtsError.Network,
            ),
            controller.state.value,
        )
        assertEquals(1, focus.releaseCalls)
    }

    @Test
    fun ownerSurrenderPausesAtTheRetainedPosition() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak("One. Two.", Locale.US)
        engine.complete(0)

        // Another app took playback over (permanent focus loss): the session
        // pauses at its retained position instead of being destroyed (#1484).
        focus.surrender()

        val paused = controller.state.value as TtsState.Paused
        assertEquals(1, paused.chunkIndex)
        assertEquals(1, focus.releaseCalls)

        // The retained session resumes exactly where the interruption left it.
        controller.resume()
        assertTrue(controller.state.value is TtsState.Speaking)
        assertEquals(1, (controller.state.value as TtsState.Speaking).chunkIndex)
    }

    @Test
    fun explicitStopCancelsEngineQueueAndReleasesFocus() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)
        controller.speak("One. Two.", Locale.US)

        controller.stop()

        assertTrue(controller.state.value is TtsState.Idle)
        assertEquals(1, focus.releaseCalls)
        assertEquals(2, engine.stopCalls)
    }

    @Test
    fun unavailableEngineOrBlankTextDoesNotAcquireFocus() {
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)

        assertFalse(controller.speak("message", Locale.US))
        controller.attachEngine(FakeTtsSpeechEngine())
        assertFalse(controller.speak("   ", Locale.US))

        assertEquals(0, focus.acquireCalls)
    }

    @Test
    fun unsupportedLocaleDoesNotStartPlaybackAndReleasesFocus() {
        val engine = FakeTtsSpeechEngine(languageResult = TextToSpeech.LANG_NOT_SUPPORTED)
        val focus = FakeTtsAudioFocus()
        val controller = controller(focus)
        controller.attachEngine(engine)

        assertFalse(controller.speak("One.", Locale.US))

        assertTrue(engine.spoken.isEmpty())
        assertEquals(
            errorTts(TtsError.Synthesis, 0, 1, 0, 1, "One.", messageProgressGeneration = 0L),
            controller.state.value,
        )
        assertEquals(1, focus.acquireCalls)
        assertEquals(1, focus.releaseCalls)
    }

    @Test
    fun staleCallbacksFromAReplacedEngineCannotMutateTheNewQueue() {
        val firstEngine = FakeTtsSpeechEngine()
        val secondEngine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(firstEngine)
        controller.speak("Old one. Old two.", Locale.US)
        val staleCompletion = firstEngine.completionCallback
        val staleError = firstEngine.errorCallback
        val staleRange = firstEngine.rangeCallback
        val staleStop = firstEngine.stopCallback
        val staleId = firstEngine.spoken.first().utteranceId

        controller.attachEngine(secondEngine)
        controller.speak("New one. New two.", Locale.US)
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
            controller.state.value,
        )
        assertEquals(listOf("New one.", "New two."), secondEngine.spoken.map { it.text })
    }

    @Test
    fun speechRateIsReReadAtEverySentenceBoundary() {
        val engine = FakeTtsSpeechEngine()
        val focus = FakeTtsAudioFocus()
        var rate = 1.0f
        val controller =
            TtsController(
                audioFocus = focus,
                maxChunkLength = 4_000,
                speechRate = { rate },
            )
        controller.attachEngine(engine)

        assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))
        rate = 1.5f
        controller.onSpeechRateChanged()

        // The current sentence keeps its rate; nothing is re-queued yet.
        assertEquals(1.0f, engine.appliedRates.last())

        engine.complete(0)

        // At the boundary the remaining chunks re-queue with the new rate.
        assertEquals(1.5f, engine.appliedRates.last())
        assertEquals("Second sentence.", engine.spoken.last().text)
        assertEquals(
            speakingTts(1, 2, 0, 1, "First sentence. Second sentence.", sentenceIndex = 1, sentenceCount = 2),
            controller.state.value,
        )
    }

    /** Lookahead batch submission reads speechRate once per batch instead of once per chunk. */
    @Test
    fun speechRateIsReadOncePerLookaheadBatchOnStart() {
        val engine = FakeTtsSpeechEngine()
        var rateReads = 0
        val controller =
            TtsController(
                audioFocus = FakeTtsAudioFocus(),
                maxChunkLength = 4_000,
                speechRate = {
                    rateReads += 1
                    1.5f
                },
            )
        controller.attachEngine(engine)

        assertTrue(controller.speak("One. Two. Three. Four. Five.", Locale.US))

        assertEquals(3, engine.spoken.size)
        assertEquals(1, rateReads)
        assertEquals(listOf(1.5f, 1.5f, 1.5f), engine.appliedRates)
    }

    @Test
    fun remainingTimeEstimateAdoptsTheRequeuedRateAtTheSentenceBoundary() {
        var requestedRate = 1f
        var now = 0L
        val acceleratedEngine = FakeTtsSpeechEngine()
        val acceleratedController =
            TtsController(
                audioFocus = FakeTtsAudioFocus(),
                maxChunkLength = 500,
                speechRate = { requestedRate },
                clock = { now },
            )
        acceleratedController.attachEngine(acceleratedEngine)

        val sentence = List(80) { "word" }.joinToString(" ") + "."
        val text = "$sentence $sentence"
        assertTrue(acceleratedController.speak(text, Locale.US))
        acceleratedEngine.start(0)
        val beforeRateChange = requireNotNull(acceleratedController.estimatedMessageRemainingSeconds())

        requestedRate = 2f
        acceleratedController.onSpeechRateChanged()
        assertEquals(
            "the audible sentence must retain its original rate until the boundary",
            beforeRateChange,
            acceleratedController.estimatedMessageRemainingSeconds(),
        )

        acceleratedEngine.complete(0)
        assertEquals(2f, acceleratedEngine.appliedRates.last())
        acceleratedEngine.start(acceleratedEngine.spoken.lastIndex)
        val acceleratedBoundaryEstimate =
            requireNotNull(acceleratedController.estimatedMessageRemainingSeconds())

        val controlEngine = FakeTtsSpeechEngine()
        val controlController =
            TtsController(
                audioFocus = FakeTtsAudioFocus(),
                maxChunkLength = 500,
                speechRate = { 1f },
                clock = { now },
            )
        controlController.attachEngine(controlEngine)
        assertTrue(controlController.speak(text, Locale.US))
        controlEngine.start(0)
        controlEngine.complete(0)
        controlEngine.start(controlEngine.spoken.lastIndex)
        val controlBoundaryEstimate = requireNotNull(controlController.estimatedMessageRemainingSeconds())

        assertTrue(
            "the estimate must adopt the faster rate applied to the requeued sentence",
            acceleratedBoundaryEstimate < controlBoundaryEstimate,
        )
    }

    /** Remaining time stays readable under concurrent access and follows the audible utterance's rate. */
    @Test
    fun remainingTimeEstimateUsesTheControllerLockAndHoldsTheAudibleRate() {
        val engine = FakeTtsSpeechEngine()
        var rate = 1f
        var now = 0L
        val controller =
            TtsController(
                audioFocus = FakeTtsAudioFocus(),
                maxChunkLength = 4_000,
                speechRate = { rate },
                clock = { now },
            )
        controller.attachEngine(engine)
        val text = List(80) { "word" }.joinToString(" ") + "."
        assertTrue(controller.speak(text, Locale.US))
        engine.start(0)
        now += 1_000L
        val initial = requireNotNull(controller.estimatedMessageRemainingSeconds())

        val entered = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val concurrentEstimate = AtomicReference<Int?>()
        lateinit var reader: Thread
        synchronized(controller) {
            reader =
                thread(start = true, name = "tts-remaining-time-reader") {
                    entered.countDown()
                    concurrentEstimate.set(controller.estimatedMessageRemainingSeconds())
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
        engine.range(0, halfway, halfway + 4)
        val progressed = requireNotNull(controller.estimatedMessageRemainingSeconds())
        assertTrue("progress must reduce the rendered remaining time", progressed < initial)

        // A rate change only re-queues pending chunks at the next boundary, so the
        // sentence already being spoken keeps the rate it was enqueued with.
        rate = 2f
        controller.onSpeechRateChanged()
        val afterRateChange = requireNotNull(controller.estimatedMessageRemainingSeconds())
        assertEquals(
            "a rate change must not shorten the estimate while the audible sentence keeps its rate",
            progressed,
            afterRateChange,
        )
    }

    @Test
    fun naturalPlaybackDoesNotRepeatAnUnchangedSenderAnnouncement() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)

        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", "Alice", "First."),
                TtsSpeakableEntry("ALICE", "Alice", "Second."),
            ),
            Locale.US,
        )

        assertEquals(listOf("Alice: First.", "Second."), engine.spoken.map { it.text })
    }

    @Test
    fun appendExtendsAnActiveQueueAndSpeaksTheNewSentences() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        controller.speak("First. Second.", Locale.US)

        assertTrue(controller.appendSpeech(TtsSpeakableEntry("", "", "Third."), Locale.US))

        assertEquals(
            speakingTts(0, 3, 0, 2, "First. Second.", sentenceIndex = 0, sentenceCount = 2),
            controller.state.value,
        )
        assertEquals(listOf("First.", "Second.", "Third."), engine.spoken.map { it.text })
        engine.complete(0)
        engine.complete(1)
        engine.complete(2)
        assertEquals(idleTts(3, 3, 2, 2, "Third.", sentenceIndex = 1, sentenceCount = 1), controller.state.value)
    }

    @Test
    fun appendRejectsBlankEntryWithoutChangingActiveQueue() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        controller.speak("One.", Locale.US)
        val stateBeforeAppend = controller.state.value

        assertFalse(controller.appendSpeech(TtsSpeakableEntry("bob", "Bob", "   "), Locale.US))

        assertEquals(stateBeforeAppend, controller.state.value)
        assertEquals(listOf("One."), engine.spoken.map { it.text })
    }

    @Test
    fun everyFinalEnginePayloadStaysWithinMaxSpeechInputLength() {
        val maxLen = 30
        val displayName = "Alexandra"
        val announcementPrefix = "$displayName: "
        val longBody = "alpha beta gamma delta epsilon zeta eta theta iota"
        val engine = FakeTtsSpeechEngine()
        val controller =
            TtsController(
                audioFocus = FakeTtsAudioFocus(),
                maxChunkLength = maxLen,
            )
        controller.attachEngine(engine)

        controller.speak(
            listOf(TtsSpeakableEntry("alice", "  $displayName  ", longBody)),
            Locale.US,
        )
        val initialPayloads = engine.spoken.map { it.text }
        assertTrue(
            "initial playback must keep every engine payload within the limit",
            initialPayloads.all { it.length <= maxLen },
        )
        assertEquals(longBody, bodyTextFromEnginePayloads(initialPayloads, displayName))
        assertTrue(initialPayloads.size > 1)
        assertTrue(initialPayloads.first().startsWith(announcementPrefix))

        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", displayName, "First bit."),
                TtsSpeakableEntry("alice", displayName, "Second bit."),
            ),
            Locale.US,
        )
        val naturalPayloads = engine.spoken.drop(initialPayloads.size).map { it.text }
        assertEquals(listOf("$displayName: First bit.", "Second bit."), naturalPayloads)

        controller.speak(
            listOf(
                TtsSpeakableEntry("alice", displayName, "Skip me."),
                TtsSpeakableEntry("alice", displayName, longBody),
            ),
            Locale.US,
        )
        val beforeJumpCount = engine.spoken.size
        controller.skipNextMessage()
        val jumpPayloads = engine.spoken.drop(beforeJumpCount).map { it.text }
        assertTrue(
            "message jumps must keep every engine payload within the limit",
            jumpPayloads.all { it.length <= maxLen },
        )
        assertEquals(longBody, bodyTextFromEnginePayloads(jumpPayloads, displayName))
        assertTrue(jumpPayloads.first().startsWith(announcementPrefix))
    }

    @Test
    fun historyWindowExtensionIgnoresTheAutoReadCapAndEvictsAtItsOwnBound() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        val initial = (1..55).map { entryWithId("m%02d".format(it)) }
        assertTrue(controller.speak(initial, Locale.US))
        assertEquals(TTS_AUTO_READ_MAX_MESSAGES, controller.queuedMessageIds().size)

        val newer = (51..65).map { entryWithId("m%02d".format(it)) }
        val extended =
            controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Newer,
                entries = newer,
                targetMessageIdHex = "m51",
                targetSentence = TtsWindowSentenceTarget.First,
            )

        assertTrue(extended)
        // 50 + 15 exceeds the history bound, so the oldest head evicts — the
        // deliberate session is capped by eviction, never by the auto-read cap.
        assertEquals(TTS_HISTORY_WINDOW_MAX_MESSAGES, controller.queuedMessageIds().size)
        assertEquals("m06", controller.queuedMessageIds().first())
        assertEquals("m65", controller.queuedMessageIds().last())
        val state = controller.state.value as TtsState.Speaking
        assertEquals(45, state.messageIndex)
        assertEquals("Text m51.", state.messagePreview)
    }

    @Test
    fun historyWindowExtensionRefusesWhenNoSessionIsActive() {
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(FakeTtsSpeechEngine())

        assertFalse(
            controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Older,
                entries = listOf(entryWithId("m1")),
                targetMessageIdHex = "m1",
                targetSentence = TtsWindowSentenceTarget.First,
            ),
        )
    }

    @Test
    fun historyWindowExtensionRefusesAnEmptyExtensionInsteadOfMovingTheCursor() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)
        assertTrue(controller.speak(listOf(entryWithId("m1"), entryWithId("m2")), Locale.US))
        controller.skipNextMessage()
        val stateBefore = controller.state.value
        val spokenBefore = engine.spoken.size

        // Nothing in the page projected to speech, so the extension is empty
        // while its target is already queued.
        assertFalse(
            controller.extendReadAloudWindow(
                direction = TtsHistoryDirection.Older,
                entries =
                    listOf(
                        TtsSpeakableEntry(
                            senderKey = "alice",
                            senderDisplayName = "Alice",
                            text = "   ",
                            messageIdHex = "m1",
                        ),
                    ),
                targetMessageIdHex = "m1",
                targetSentence = TtsWindowSentenceTarget.First,
            ),
        )

        assertEquals(listOf("m1", "m2"), controller.queuedMessageIds())
        assertEquals(stateBefore, controller.state.value)
        assertEquals(spokenBefore, engine.spoken.size)
    }

    @Test
    fun deferredMessageNavigationReportsEdgesThroughTheController() {
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(FakeTtsSpeechEngine())
        controller.speak(listOf(entryWithId("m1")), Locale.US)

        assertEquals(TtsNavigationOutcome.AtOlderEdge, controller.skipPreviousMessage(deferAtEdge = true))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, controller.skipNextMessage(deferAtEdge = true))
        assertTrue(controller.state.value is TtsState.Speaking)

        controller.stop()

        assertEquals(TtsNavigationOutcome.Inactive, controller.skipNextMessage(deferAtEdge = true))
    }

    private fun entryWithId(id: String): TtsSpeakableEntry =
        TtsSpeakableEntry(
            senderKey = "alice",
            senderDisplayName = "Alice",
            text = "Text $id.",
            messageIdHex = id,
        )

    @Test
    fun appendNeverResurrectsAnIdleSession() {
        val engine = FakeTtsSpeechEngine()
        val controller = controller(FakeTtsAudioFocus())
        controller.attachEngine(engine)

        assertFalse(controller.appendSpeech(TtsSpeakableEntry("", "", "Orphan."), Locale.US))
        assertTrue(engine.spoken.isEmpty())
    }

    /** Keeps real start callbacks deterministic without Android's platform clock or a background ticker. */
    private fun controllerWithTestClock(): TtsController =
        TtsController(
            audioFocus = FakeTtsAudioFocus(),
            maxChunkLength = 4_000,
            clock = { 0L },
        )

    private fun controller(focus: FakeTtsAudioFocus): TtsController =
        TtsController(
            audioFocus = focus,
            maxChunkLength = 4_000,
        )

    private fun bodyTextFromEnginePayloads(
        payloads: List<String>,
        displayName: String,
    ): String {
        val prefix = "$displayName: "
        return payloads.joinToString(" ") { payload ->
            if (payload.startsWith(prefix)) payload.removePrefix(prefix) else payload
        }
    }

    private data class Spoken(
        val text: String,
        val utteranceId: String,
    )

    private class FakeTtsSpeechEngine(
        private val speakResult: Int = TextToSpeech.SUCCESS,
        private val languageResult: Int = TextToSpeech.LANG_AVAILABLE,
        private val effectiveLocales: ArrayDeque<Locale> = ArrayDeque(),
    ) : TtsSpeechEngine {
        val spoken = mutableListOf<Spoken>()
        var stopCalls = 0
            private set
        var locale: Locale? = null
        var startCallback: ((String?) -> Unit)? = null
        var completionCallback: ((String?) -> Unit)? = null
        var errorCallback: ((String?, Int) -> Unit)? = null
        var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null
        var stopCallback: ((String?, Boolean) -> Unit)? = null

        override val effectiveLocale: Locale?
            get() = effectiveLocales.removeFirstOrNull()

        override fun setLanguage(locale: Locale): Int {
            this.locale = locale
            return languageResult
        }

        val appliedRates = mutableListOf<Float>()

        override fun setSpeechRate(rate: Float) {
            appliedRates += rate
        }

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            startCallback = onStart
            completionCallback = onDone
            errorCallback = onError
            rangeCallback = onRangeStart
            stopCallback = onStop
        }

        override fun clearCallbacks() {
            startCallback = null
            completionCallback = null
            errorCallback = null
            rangeCallback = null
            stopCallback = null
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            spoken += Spoken(text, utteranceId)
            return speakResult
        }

        override fun stop() {
            stopCalls += 1
        }

        fun start(index: Int) {
            startCallback?.invoke(spoken[index].utteranceId)
        }

        fun complete(index: Int) {
            completionCallback?.invoke(spoken[index].utteranceId)
        }

        fun fail(
            index: Int,
            errorCode: Int,
        ) {
            errorCallback?.invoke(spoken[index].utteranceId, errorCode)
        }

        fun range(
            index: Int,
            start: Int,
            end: Int,
        ) {
            rangeCallback?.invoke(spoken[index].utteranceId, start, end, 0)
        }

        fun stopped(index: Int) {
            stopCallback?.invoke(spoken[index].utteranceId, true)
        }
    }

    private class FakeTtsAudioFocus(
        private val acquireResults: ArrayDeque<Boolean> = ArrayDeque(),
    ) : TtsAudioFocus {
        var acquireCalls = 0
        var releaseCalls = 0
        private var onFocusLoss: (() -> Unit)? = null
        private var onOwnerSurrender: (() -> Unit)? = null

        override fun acquire(
            onFocusLoss: () -> Unit,
            onOwnerSurrender: () -> Unit,
        ): Boolean {
            acquireCalls += 1
            this.onFocusLoss = onFocusLoss
            this.onOwnerSurrender = onOwnerSurrender
            return acquireResults.removeFirstOrNull() ?: true
        }

        override fun release() {
            releaseCalls += 1
        }

        fun loseFocus() {
            onFocusLoss?.invoke()
        }

        fun surrender() {
            onOwnerSurrender?.invoke()
        }
    }
}
