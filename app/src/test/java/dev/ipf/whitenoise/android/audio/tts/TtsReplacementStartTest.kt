package dev.ipf.whitenoise.android.audio.tts

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * A new start ends whatever was playing, applies its language with nothing audible, then begins. These tests cover
 * what else can happen while that start applies its language.
 */
class TtsReplacementStartTest {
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
     * A new start ends a session parked for a history seek. When that seek's target loads while the start applies its
     * language, it does not begin playing, and the start keeps its headphone listener until it begins itself.
     */
    @Test
    fun parkedSeekThatLoadsDuringANewStartNeverPlays() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1")
            harness.pager.newerPages.addLast(listOf(harness.record("m2")))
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
            assertTrue("only the new start's placeholder", harness.controller.state.value is TtsState.Preparing)
            assertEquals("the pending start keeps its listener", 1, harness.noisyRoutes.listeners)
            gate.countDown()

            assertTrue(start.await())
            assertTrue(harness.spokenTexts().none { it.contains("m2") })
            assertTrue(harness.spokenTexts().last().contains("new"))
        }

    /**
     * A synchronous start replaces a prepared start still applying its language, which then never begins, and gives
     * focus back when its own playback ends.
     */
    @Test
    fun synchronousStartCancelsAPendingStart() =
        runTest {
            val harness = SessionHarness(this)
            val gate = CountDownLatch(1)
            val start = heldStart(harness, gate)

            harness.speakConversation("sync")
            harness.engine.complete(0)
            gate.countDown()

            assertFalse(start.await())
            assertTrue(harness.controller.state.value is TtsState.Idle)
            assertEquals(0, harness.noisyRoutes.listeners)
        }

    /**
     * A second start supersedes the first before asking for focus. When Android refuses that focus, which also drops
     * the headphone listener, the first start is already cancelled and can never begin on the phone speaker.
     */
    @Test
    fun secondStartDeniedFocusLeavesNoEarlierStartPending() =
        runTest {
            val harness = SessionHarness(this)
            val gate = CountDownLatch(1)
            val first = heldStart(harness, gate)
            harness.focus.grants = false

            assertFalse(harness.controller.speakAsync(listOf(harness.entry("second")), Locale.US) { true })
            assertEquals(TtsStartFailure.AudioFocusDenied, harness.controller.lastStartFailure)
            // Focus is available again, so only the earlier start's cancellation keeps it from beginning.
            harness.focus.grants = true
            gate.countDown()

            assertFalse(first.await())
            assertTrue(harness.controller.state.value is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /**
     * A history page the old session requested arrives while a new start applies its language. The start's empty
     * placeholder takes no navigation, so the old chat's text is never queued or spoken.
     */
    @Test
    fun oldHistoryPageDuringANewStartIsNotQueued() =
        runTest {
            val harness = SessionHarness(this)
            harness.loadTimeline("m1")
            harness.pager.newerPages.addLast(listOf(harness.record("m2")))
            val load = CompletableDeferred<Unit>()
            harness.pager.loadNewerGate = load
            harness.speakConversation("m1")
            harness.session.nextMessage()
            runCurrent()
            val gate = CountDownLatch(1)
            val start = heldStart(harness, gate)

            load.complete(Unit)
            advanceUntilIdle()
            assertTrue(harness.controller.state.value is TtsState.Preparing)
            gate.countDown()

            assertTrue(start.await())
            assertTrue(harness.spokenTexts().none { it.contains("m2") })
            assertTrue(harness.spokenTexts().last().contains("new"))
        }

    /**
     * A second start supersedes a first start still preparing its text before asking for focus. When Android refuses
     * that focus, which also drops the headphone listener, the first start can no longer begin on the phone speaker.
     */
    @Test
    fun secondStartDeniedFocusEndsAStartPreparingItsText() =
        runTest {
            val preparation = PausedDispatcher()
            val harness = SessionHarness(this, preparationDispatcher = preparation)
            val first = async { harness.controller.speakAsync(listOf(harness.entry("first")), Locale.US) { true } }
            runCurrent()
            preparation.runPending()
            runCurrent()
            assertTrue("the first start is preparing its text", harness.controller.state.value is TtsState.Preparing)
            assertEquals(1, harness.engine.languageThreads.size)
            harness.focus.grants = false

            assertFalse(harness.controller.speakAsync(listOf(harness.entry("second")), Locale.US) { true })
            harness.focus.grants = true
            preparation.runPending()
            runCurrent()

            assertFalse(first.await())
            assertTrue(harness.controller.state.value is TtsState.Idle)
            assertTrue(harness.spokenTexts().isEmpty())
        }

    /** Holds dispatched work until [runPending], so a test can act between preparation steps. */
    private class PausedDispatcher : CoroutineDispatcher() {
        private val pending = ConcurrentLinkedQueue<Runnable>()

        /** Queues [block] instead of running it. */
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            pending += block
        }

        /** Runs everything queued so far, and anything that queues meanwhile. */
        fun runPending() {
            while (true) {
                pending.poll()?.run() ?: return
            }
        }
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
