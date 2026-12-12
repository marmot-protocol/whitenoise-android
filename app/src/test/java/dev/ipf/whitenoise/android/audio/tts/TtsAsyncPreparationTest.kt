package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechRole
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechSourceRun
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TtsAsyncPreparationTest {
    private suspend fun SessionHarness.speakAsyncId(
        id: String,
        startRenderedHit: PreparedRenderedHit? = null,
        isCurrent: () -> Boolean = { true },
        onPreparing: () -> Boolean = { true },
    ): Boolean =
        controller.speakAsync(
            listOf(entry(id)),
            Locale.US,
            startRenderedHit = startRenderedHit,
            isCurrent = isCurrent,
            onPreparing = onPreparing,
        )

    private suspend fun TestScope.runHeldLanguagePreflight(
        harness: SessionHarness,
        id: String,
        whileHeld: () -> Unit,
    ): Boolean {
        val hold = harness.engine.holdNextLanguageChange()
        val start = async { harness.speakAsyncId(id) }
        runCurrent()
        hold.started.awaitSignal()
        whileHeld()
        hold.release.countDown()
        return start.await()
    }

    /** Rejects invalid rendered coordinates rather than speaking a guessed fallback sentence. */
    @Test
    fun invalidRenderedHitNeverFallsBackToTheDocumentTop() =
        runSessionTest { harness ->
            assertFalse(harness.controller.speak(emptyList(), Locale.US))
            assertEquals(TtsStartFailure.EmptyContent, harness.controller.lastStartFailure)
            val result =
                harness.speakAsyncId("m1", startRenderedHit = PreparedRenderedHit("missing", "changed", 0))
            assertFalse(result)
            assertTrue(harness.spokenTexts().isEmpty())
            assertEquals(TtsStartFailure.None, harness.controller.lastStartFailure)
        }

    /** Revocation before ticket creation preserves the already-playing queue. */
    @Test
    fun alreadyRevokedSourcePreservesTheExistingSession() =
        runSessionTest { harness ->
            harness.speakConversation("m1")
            val existing = harness.state
            assertFalse(harness.speakAsyncId("m2", isCurrent = { false }))
            assertEquals(existing, harness.state)
            assertEquals(1, harness.spokenTexts().size)
        }

    /** Revocation after ticket creation prevents commitment and releases Preparing state. */
    @Test
    fun revokedSourceDuringPreparationCannotStartSpeech() =
        runSessionTest { harness ->
            var current = true
            val result =
                harness.speakAsyncId("m1", isCurrent = { current }) {
                    current = false
                    true
                }
            assertFalse(result)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /** Foreground ownership precedes preparation; commitment preserves the preparation session ID. */
    @Test
    fun naturalCompletionKeepsAnExplicitPendingStartValid() =
        runSessionTest { harness ->
            assertTrue(harness.controller.speak(listOf(harness.entry("old")), Locale.US))
            val canStart = harness.controller.speechStartProjectionGuard()
            harness.engine.complete(0)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(canStart())
            assertTrue(harness.controller.speak(listOf(harness.entry("new")), Locale.US))
            assertFalse(canStart())
        }

    @Test
    fun explicitStopInvalidatesAPendingStartEvenWhenTheSessionIdIsRetained() =
        runSessionTest { harness ->
            assertTrue(harness.controller.speak(listOf(harness.entry("old")), Locale.US))
            val canStart = harness.controller.speechStartProjectionGuard()
            harness.controller.stop()
            assertTrue(harness.state is TtsState.Idle)
            assertFalse(canStart())
        }

    @Test
    fun explicitSentenceNavigationInvalidatesAPendingStart() =
        runSessionTest { harness ->
            assertTrue(harness.controller.speak(listOf(harness.entry("old", sentences = 2)), Locale.US))
            val canStart = harness.controller.speechStartProjectionGuard()
            harness.controller.skipNextSentence()
            assertFalse(canStart())
        }

    @Test
    fun invalidSourceCannotReplaceAnExistingSession() =
        runSessionTest { harness ->
            assertTrue(harness.controller.speak(listOf(harness.entry("original")), Locale.US))
            val originalSession = harness.state.sessionId
            val spoken = harness.spokenTexts()
            val result =
                harness.speakAsyncId("stale", isCurrent = { false }) {
                    error("An invalid source must not acquire preparation ownership")
                }
            assertFalse(result)
            assertEquals(originalSession, harness.state.sessionId)
            assertEquals(spoken, harness.spokenTexts())
        }

    @Test
    fun sourceChangedDuringPreparationCannotPublishOldText() =
        runSessionTest { harness ->
            var currentSource = true
            val result =
                harness.speakAsyncId("edited", isCurrent = { currentSource }) {
                    currentSource = false
                    true
                }
            assertFalse(result)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    @Test
    fun preparingOwnsTheServiceBeforeTextWorkAndCommitsTheSameSession() =
        runSessionTest { harness ->
            var sessionId = 0L
            val result =
                harness.speakAsyncId("m1") {
                    val state = harness.state
                    sessionId = state.sessionId
                    assertTrue(state is TtsState.Preparing)
                    assertEquals(TtsPlaybackSessionModel(true, false, false, true), TtsPlaybackSessionModel.from(state))
                    true
                }
            assertTrue(result)
            assertEquals(sessionId, harness.state.sessionId)
            assertTrue(harness.state is TtsState.Speaking)
        }

    /** Explicit stop invalidates a pending ticket even after its foreground callback succeeds. */
    @Test
    fun stopDuringPreparationCannotPublishAfterwards() =
        runSessionTest { harness ->
            val result =
                harness.speakAsyncId("m1") {
                    harness.controller.stop()
                    true
                }
            assertFalse(result)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /** Refusing foreground ownership leaves no private speech or lingering preparation. */
    @Test
    fun rejectedForegroundOwnerCancelsPreparation() =
        runSessionTest { harness ->
            val result = harness.speakAsyncId("m1") { false }
            assertFalse(result)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /** Inline-code expansion does not move a prose hit into the wrong prepared sentence. */
    @Test
    fun renderedHitStartsAtPreparedSentenceAfterInlineCodeExpansion() =
        runSessionTest { harness ->
            val text = "Run foo() now. Then stop."
            val proseTail = " now. Then stop."
            val entry =
                TtsSpeakableEntry(
                    senderKey = "alice",
                    senderDisplayName = "Alice",
                    text = text,
                    messageIdHex = "m1",
                    projectionId = "projection-m1",
                    spokenTextSpans =
                        listOf(
                            TtsSpokenTextSpan(TtsTextRange(0, 4), TtsVisibleTextSpan("prose-before", 0, 4)),
                            TtsSpokenTextSpan(TtsTextRange(4, 9), TtsVisibleTextSpan("inline-code", 0, 5)),
                            TtsSpokenTextSpan(
                                TtsTextRange(9, text.length),
                                TtsVisibleTextSpan("prose-after", 0, proseTail.length),
                            ),
                        ),
                    visibleLeaves =
                        linkedMapOf("prose-before" to "Run ", "inline-code" to "foo()", "prose-after" to proseTail),
                    speechRoles =
                        linkedMapOf(
                            "prose-before" to SpeechSourceRun("prose-before", "Run ", SpeechRole.Prose),
                            "inline-code" to SpeechSourceRun("inline-code", "foo()", SpeechRole.InlineCode),
                            "prose-after" to SpeechSourceRun("prose-after", proseTail, SpeechRole.Prose),
                        ),
                )

            assertTrue(
                harness.controller.speakAsync(
                    listOf(entry),
                    Locale.US,
                    startRenderedHit = PreparedRenderedHit("prose-after", proseTail, proseTail.indexOf("Then")),
                ) { true },
            )

            assertTrue(harness.spokenTexts().first().contains("Then stop"))
            assertFalse(harness.spokenTexts().first().contains("foo"))
        }

    /** A prepared start applies its language once, on the preparation dispatcher, never on the caller's thread. */
    @Test
    fun preparedStartAppliesItsLanguageOnceOffTheCaller() =
        runSessionTest { harness ->
            val caller = Thread.currentThread()

            assertTrue(harness.speakAsyncId("m1"))

            assertEquals(1, harness.engine.languageThreads.size)
            assertNotSame(caller, harness.engine.languageThreads.single())
        }

    /**
     * While a new start's language change waits on the engine, as it does behind a slow voice check on the playback
     * connection, the caller's thread stays free and a stop goes through at once. The superseded start never speaks.
     */
    @Test
    fun slowLanguagePreflightNeverHoldsTheCallerOrTheControllerLock() =
        runSessionTest { harness ->
            harness.speakConversation("old")
            val caller = Thread.currentThread()

            val started =
                runHeldLanguagePreflight(harness, "new") {
                    assertNotSame("language change on the caller", caller, harness.engine.languageThreads.last())
                    val stopper = Executors.newSingleThreadExecutor()
                    try {
                        stopper.submit(harness.controller::stop).get(1, TimeUnit.SECONDS)
                    } finally {
                        stopper.shutdownNow()
                    }
                }

            assertFalse(started)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(1, harness.spokenTexts().size)
        }

    /**
     * Headphones that disconnect while a start from Idle applies its language cancel that start: its audio focus and
     * route listener are given back at once, and it never speaks once the language change returns.
     */
    @Test
    fun headphoneDisconnectDuringLanguagePreflightCancelsTheStart() =
        runSessionTest { harness ->
            val started =
                runHeldLanguagePreflight(harness, "m1") {
                    assertEquals(1, harness.noisyRoutes.listeners)
                    harness.noisyRoutes.disconnect()
                    assertEquals(harness.focus.acquires, harness.focus.releases)
                    assertEquals(0, harness.noisyRoutes.listeners)
                }

            assertFalse(started)
            assertTrue(harness.state is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /** A stop while a start from Idle applies its language gives back the focus that start claimed. */
    @Test
    fun stopDuringLanguagePreflightFromIdleGivesBackItsFocus() =
        runSessionTest { harness ->
            val started = runHeldLanguagePreflight(harness, "m1") { harness.controller.stop() }

            assertFalse(started)
            assertEquals(harness.focus.acquires, harness.focus.releases)
            assertEquals(0, harness.noisyRoutes.listeners)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /**
     * A new start ends the playing message before its language is applied, so nothing is audible while the engine
     * changes language, and shows a placeholder session so Stop stays available. A headphone disconnect before the
     * start commits cancels it, ending the placeholder and releasing its focus and listener.
     */
    @Test
    fun newStartStopsThePlayingMessageAndADisconnectCancelsIt() =
        runSessionTest { harness ->
            harness.speakConversation("old")
            val callsBefore = harness.engine.calls.size

            val started =
                runHeldLanguagePreflight(harness, "new") {
                    assertTrue("a placeholder keeps Stop available", harness.state is TtsState.Preparing)
                    val calls = harness.engine.calls.drop(callsBefore)
                    assertTrue("the start stopped the playing message", "stop" in calls)
                    assertTrue("stopped before the language change", calls.indexOf("stop") < calls.indexOf("language"))
                    assertEquals("the pending start keeps its listener", 1, harness.noisyRoutes.listeners)
                    harness.noisyRoutes.disconnect()
                }

            assertFalse(started)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(1, harness.spokenTexts().size)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /**
     * A start whose caller is cancelled while its language change waits for silence never changes the engine's
     * language, even though no stop or newer start invalidated it.
     */
    @Test
    fun cancelledStartNeverChangesTheLanguage() =
        runSessionTest { harness ->
            val hold = harness.engine.holdNextSilenceWait()
            val start = async { harness.speakAsyncId("m1") }
            runCurrent()
            hold.started.awaitSignal()

            start.cancel()
            hold.release.countDown()
            start.join()

            assertTrue("no language change reached the engine", "language" !in harness.engine.calls)
            assertTrue(harness.state is TtsState.Idle)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /** A new start the engine refuses leaves nothing playing, and reports the refusal instead of resuming. */
    @Test
    fun refusedStartLeavesNothingPlaying() =
        runSessionTest { harness ->
            harness.speakConversation("old")
            harness.engine.languageStatus = TextToSpeech.LANG_MISSING_DATA

            assertFalse(harness.speakAsyncId("new"))

            assertTrue(harness.state is TtsState.Idle)
            assertEquals(TtsStartFailure.UnsupportedLanguage, harness.controller.lastStartFailure)
            assertEquals(1, harness.spokenTexts().size)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /**
     * A prepared start shows its session before it applies its language and keeps that session until it speaks, so
     * the media-session Stop bound when it is shown works throughout the language check.
     */
    @Test
    fun preparedStartShowsItsSessionBeforeTheLanguageChange() =
        runSessionTest { harness ->
            var shown: Long? = null
            var languageChangesWhenShown = -1

            assertTrue(
                harness.speakAsyncId("m1") {
                    shown = harness.state.sessionId
                    languageChangesWhenShown = harness.engine.languageThreads.size
                    true
                },
            )

            assertEquals(0, languageChangesWhenShown)
            assertTrue(harness.state is TtsState.Speaking)
            assertEquals(shown, harness.state.sessionId)
        }
}
