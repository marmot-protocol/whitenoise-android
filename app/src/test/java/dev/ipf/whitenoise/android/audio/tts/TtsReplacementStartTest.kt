package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A new start pauses the message playing, applies its language, then replaces that message, resumes it after a
 * refusal, or ends it. These tests cover what else can happen to the paused message and the start in between.
 */
class TtsReplacementStartTest {
    /**
     * Resuming the paused message while the new start applies its language cancels that start: the message keeps
     * playing with its focus and headphone listener, and the start never replaces it.
     */
    @Test
    fun resumingThePausedMessageCancelsTheNewStart() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakConversation("old")
            val gate = CountDownLatch(1)
            val start = heldStart(harness, gate)

            harness.controller.resume()
            gate.countDown()

            assertFalse(start.await())
            assertTrue(harness.controller.state.value is TtsState.Speaking)
            assertEquals("the resumed message keeps its listener", 1, harness.noisyRoutes.listeners)
            assertEquals(2, harness.spokenTexts().size)
            assertEquals(harness.spokenTexts().first(), harness.spokenTexts().last())
        }

    /** When a second start supersedes the first and is refused, the message the first one paused still resumes. */
    @Test
    fun refusedSecondStartStillResumesTheMessageTheFirstPaused() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakConversation("old")
            val gate = CountDownLatch(1)
            val first = heldStart(harness, gate)
            harness.engine.languageStarted = CountDownLatch(1)
            val second = async { harness.controller.speakAsync(listOf(harness.entry("second")), Locale.US) { true } }
            runCurrent()
            assertTrue(harness.engine.languageStarted.await(5, TimeUnit.SECONDS))
            harness.engine.languageStatus = TextToSpeech.LANG_MISSING_DATA
            gate.countDown()

            assertFalse(first.await())
            assertFalse(second.await())
            assertTrue(harness.controller.state.value is TtsState.Speaking)
            assertEquals(harness.spokenTexts().first(), harness.spokenTexts().last())
        }

    /** Replacing the engine while a start applies its language cancels the start and gives back its focus. */
    @Test
    fun engineReplacementDuringTheLanguageChangeGivesBackTheStartsFocus() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakConversation("old")
            val gate = CountDownLatch(1)
            val start = heldStart(harness, gate)

            harness.controller.attachEngine(FakeSessionEngine())
            gate.countDown()

            assertFalse(start.await())
            assertTrue(harness.controller.state.value is TtsState.Idle)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /**
     * A start dropped after its engine took another language does not resume the paused message, which would then be
     * read in the wrong language: that message ends instead.
     */
    @Test
    fun droppedStartAfterALanguageChangeEndsThePausedMessage() =
        runTest {
            val harness = SessionHarness(this)
            harness.speakConversation("old")
            var current = true
            harness.engine.languageStarted = CountDownLatch(1)
            val gate = CountDownLatch(1)
            harness.engine.languageGate = gate
            val french = listOf(harness.entry("new"))
            val start = async { harness.controller.speakAsync(french, Locale.FRANCE, isCurrent = { current }) { true } }
            runCurrent()
            assertTrue(harness.engine.languageStarted.await(5, TimeUnit.SECONDS))
            current = false
            gate.countDown()

            assertFalse(start.await())
            assertTrue(harness.controller.state.value is TtsState.Idle)
            assertEquals(1, harness.spokenTexts().size)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /**
     * A refused start claimed over a session parked for a seek leaves that session alone: it keeps its focus and
     * headphone listener, and plays the seek target once it loads.
     */
    @Test
    fun refusedStartOverAParkedSeekLetsTheSeekCarryOn() =
        runTest {
            // Text preparation runs on the test scheduler, so advanceUntilIdle covers the seek target's preparation.
            val harness = SessionHarness(this, preparationDispatcher = StandardTestDispatcher(testScheduler))
            harness.loadTimeline("m1")
            harness.pager.newerPages.addLast(listOf(harness.record("m2")))
            val load = CompletableDeferred<Unit>()
            harness.pager.loadNewerGate = load
            harness.speakConversation("m1")
            harness.session.requestSentenceSeek("m2", 2uL, 0, "")
            runCurrent()
            harness.engine.complete(0)
            assertTrue(harness.controller.state.value is TtsState.Preparing)
            harness.engine.languageStatus = TextToSpeech.LANG_MISSING_DATA

            assertFalse(harness.controller.speakAsync(listOf(harness.entry("new")), Locale.US) { true })
            load.complete(Unit)
            advanceUntilIdle()

            assertTrue(harness.controller.state.value is TtsState.Speaking)
            assertTrue(harness.spokenTexts().last().contains("m2"))
            assertEquals(1, harness.noisyRoutes.listeners)
        }

    /**
     * A parked seek whose history load fails while a new start applies its language pauses the session, but leaves the
     * start's focus and headphone listener in place: a disconnect in that window still cancels the start.
     */
    @Test
    fun failedParkedSeekDuringALanguageChangeKeepsTheStartsListener() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1")
            harness.pager.newerPages.addLast(listOf(harness.record("m2")))
            harness.pager.failNextNewerLoads = 1
            val load = CompletableDeferred<Unit>()
            harness.pager.loadNewerGate = load
            harness.speakConversation("m1")
            harness.session.requestSentenceSeek("m2", 2uL, 0, "")
            runCurrent()
            harness.engine.complete(0)
            assertTrue("parked for the seek", harness.controller.state.value is TtsState.Preparing)
            val gate = CountDownLatch(1)
            val start = heldStart(harness, gate)

            load.complete(Unit)
            advanceUntilIdle()
            assertTrue(harness.controller.state.value is TtsState.Paused)
            assertEquals("the pending start keeps its listener", 1, harness.noisyRoutes.listeners)
            harness.noisyRoutes.disconnect()
            gate.countDown()

            assertFalse(start.await())
            assertEquals(0, harness.noisyRoutes.listeners)
            assertEquals(1, harness.spokenTexts().size)
        }

    /** Starts "new" from the test thread and returns once its language change is held on [gate]. */
    private fun TestScope.heldStart(
        harness: SessionHarness,
        gate: CountDownLatch,
    ): Deferred<Boolean> {
        harness.engine.languageStarted = CountDownLatch(1)
        harness.engine.languageGate = gate
        val start = async { harness.controller.speakAsync(listOf(harness.entry("new")), Locale.US) { true } }
        runCurrent()
        assertTrue(harness.engine.languageStarted.await(5, TimeUnit.SECONDS))
        return start
    }
}
