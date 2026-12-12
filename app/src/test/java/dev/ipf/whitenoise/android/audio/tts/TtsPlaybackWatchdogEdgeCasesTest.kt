package dev.ipf.whitenoise.android.audio.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Deterministic JVM tests for watchdog handoff/acceptance, token races, early start, range renewal, and cancel. */
class TtsPlaybackWatchdogEdgeCasesTest {
    @Test
    fun asyncHandoffDelaysStartupDeadlineUntilFrameworkSpeakAcceptance() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine(asyncAcceptance = true)
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        assertTrue(controller.speak("First sentence.", Locale.US))
        // 15s voice check exceeds 10s startup timeout but stays under 25s handoff timeout.
        scheduler.advanceBy(15_000L)
        assertTrue(
            "slow handoff before speak() acceptance must not trip 10s startup timer",
            controller.state.value is TtsState.Speaking,
        )

        // Framework accepts speak(): startup deadline now opens for 10s from acceptance.
        engine.accept(0)
        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS - 1L)
        assertTrue(controller.state.value is TtsState.Speaking)

        scheduler.advanceBy(1L)
        val paused = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(1, engine.stalledCalls)
    }

    @Test
    fun earlyBufferedStartPromotesToTerminalDeadlineWithoutPrematureStartupStall() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        val secondSentence = "Word ".repeat(30).trim() + "."
        assertTrue(controller.speak("First. $secondSentence", Locale.US))
        engine.start(0)
        // Engine fires onStart for buffered chunk 1 before chunk 0 finishes.
        engine.start(1)
        engine.complete(0)
        assertEquals(1, (controller.state.value as TtsState.Speaking).chunkIndex)

        // Chunk 1 must already be on its terminal deadline, not tripped by the 10s startup deadline.
        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS + 1_000L)
        assertTrue(
            "promoted early-started chunk must not trip startup timeout",
            controller.state.value is TtsState.Speaking,
        )

        val expectedTerminal = (secondSentence.length * 250L)
        scheduler.advanceBy(expectedTerminal - TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS - 1_000L)
        val paused = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(1, paused.chunkIndex)
    }

    @Test
    fun sparseRangeCallbacksOnSlowLongChunkPreserveRemainingDurationAllowance() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine, speechRate = { 0.1f })

        val longSentence = "Word ".repeat(80).trim() + "."
        assertTrue(controller.speak(longSentence, Locale.US))
        engine.start(0)

        // At 0.1x, conservative total duration is >> 180s; advancing 240s must not false-trip.
        scheduler.advanceBy(240_000L)
        assertTrue("healthy 0.1x long chunk must survive past 180s", controller.state.value is TtsState.Speaking)

        // Sparse forward range callbacks at 0.1x keep at least the conservative remaining duration (>> 30s).
        engine.range(0, start = 0, end = 4)
        scheduler.advanceBy(120_000L)
        assertTrue(
            "sparse range callback at 0.1x must not shrink allowance to 30s",
            controller.state.value is TtsState.Speaking,
        )
        assertEquals(0, engine.stalledCalls)
    }

    @Test
    fun longSenderAnnouncementWithShortMessagePreservesSlowRangeAllowance() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine, speechRate = { 0.1f })
        val longSender = "Dr. Bartholomew Montgomery Smythe Williamson Alexander III"
        val entry = TtsSpeakableEntry("sender-1", longSender, "Ok.", messageIdHex = "m1")

        assertTrue(controller.speak(listOf(entry), Locale.US))
        engine.start(0)
        // Range offset starts at the spoken sender announcement; remaining duration must count full submitted payload.
        engine.range(0, start = 0, end = 4)
        scheduler.advanceBy(90_000L)

        assertTrue(
            "long sender announcement at 0.1x must not shrink allowance to 30s based on short body length",
            controller.state.value is TtsState.Speaking,
        )
        assertEquals(0, engine.stalledCalls)
    }

    @Test
    fun forwardRangeProgressAtNormalRateExtendsPastInitialEstimateAndRecoversOnSilence() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine, speechRate = { 1.0f })

        assertTrue(controller.speak("Short spoken sentence for range renewal.", Locale.US))
        engine.start(0)

        // Advance near the 15s initial estimate, then send forward range progress to extend via the 30s floor.
        scheduler.advanceBy(10_000L)
        engine.range(0, start = 0, end = 5)
        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_RANGE_INACTIVITY_TIMEOUT_MS - 1_000L)
        assertTrue(
            "active range progress must extend past initial 15s terminal estimate",
            controller.state.value is TtsState.Speaking,
        )
        engine.range(0, start = 6, end = 12)
        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_RANGE_INACTIVITY_TIMEOUT_MS - 1_000L)
        assertTrue(controller.state.value is TtsState.Speaking)

        // Once range progress stops completely, the 30s inactivity deadline recovers cleanly.
        scheduler.advanceBy(1_000L)
        assertEquals(TtsError.Synthesis, (controller.state.value as TtsState.Paused).error)
        assertEquals(1, engine.stalledCalls)
    }

    @Test
    fun unconfirmedFastRequestedRateDoesNotShortenConservativeTerminalDeadline() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine(reportsConfirmedRate = true, confirmedRate = null)
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine, speechRate = { 2.0f })

        val sentence = "Word ".repeat(40).trim() + "."
        assertTrue(controller.speak(sentence, Locale.US))
        engine.start(0)

        // If 2.0x were trusted unconfirmed, deadline would be len * 250 / 2.0 (~25s); conservative 1.0x is ~50s.
        val unconfirmedFastDeadline = (sentence.length * 250L / 2.0f).toLong()
        scheduler.advanceBy(unconfirmedFastDeadline + 1_000L)
        assertTrue(
            "unconfirmed fast requested rate must not shorten terminal deadline",
            controller.state.value is TtsState.Speaking,
        )
    }

    @Test
    fun canceledTimerWhoseCallbackAlreadyStartedIsInertUnderTokenRevalidation() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        assertTrue(controller.speak("One. Two.", Locale.US))
        val capturedAction = requireNotNull(scheduler.lastScheduledAction())

        // Simulate a concurrent pause() invalidating the watchdog token before the timer callback acquires the lock.
        controller.pause()
        capturedAction.invoke()
        val paused = controller.state.value as TtsState.Paused
        assertEquals("late invalidated timer must not overwrite clean pause with Synthesis error", null, paused.error)
        assertEquals(0, engine.stalledCalls)
    }

    @Test
    fun staleAndParkedOnDoneHandleWatchdogCleanly() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        assertTrue(controller.speak("Only sentence.", Locale.US))
        assertEquals(1, scheduler.pendingCount())
        // Stale unknown utterance completion leaves active watchdog intact.
        engine.completeId("stale-id")
        assertEquals(1, scheduler.pendingCount())

        // Arm parked navigation and complete final chunk: watchdog must cancel so parked wait never stalls.
        assertEquals(TtsNavigationOutcome.AtNewerEdge, controller.skipNextMessage(deferAtEdge = true))
        engine.complete(0)
        assertEquals("parked terminal must cancel watchdog", 0, scheduler.pendingCount())
        scheduler.advanceBy(120_000L)
        assertEquals(0, engine.stalledCalls)
    }

    @Test
    fun lateAcceptanceAndRangeAfterOrdinaryParkingCannotRearmWatchdog() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine(asyncAcceptance = true)
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        assertTrue(controller.speak("Only sentence.", Locale.US))
        assertEquals(TtsNavigationOutcome.AtNewerEdge, controller.skipNextMessage(deferAtEdge = true))
        engine.complete(0)
        assertEquals(0, scheduler.pendingCount())

        // Late acceptance and range callbacks for the retired chunk must stay inert and never re-arm timers.
        engine.accept(0)
        engine.range(0, start = 0, end = 4)
        assertEquals("late callbacks after parking must not arm watchdog", 0, scheduler.pendingCount())
        scheduler.advanceBy(120_000L)
        assertEquals(0, engine.stalledCalls)
        assertTrue(controller.state.value is TtsState.Speaking)
    }

    @Test
    fun watchdogCancelsAcrossStopPauseCompletionReplacementAndDetach() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        // Stop
        assertTrue(controller.speak("First.", Locale.US))
        controller.stop()
        assertEquals(0, scheduler.pendingCount())

        // Pause
        assertTrue(controller.speak("Second.", Locale.US))
        controller.pause()
        assertEquals(0, scheduler.pendingCount())

        // Natural completion
        controller.resume()
        engine.complete(engine.spoken.lastIndex)
        assertEquals(0, scheduler.pendingCount())

        // Replacement cancels old generation and arms only new generation.
        assertTrue(controller.speak("Third.", Locale.US))
        val oldAction = requireNotNull(scheduler.lastScheduledAction())
        assertTrue(controller.speak("Fourth.", Locale.US))
        oldAction.invoke()
        assertEquals(0, engine.stalledCalls)
        assertTrue(controller.state.value is TtsState.Speaking)

        // Detach cancels pending watchdog.
        controller.detachEngine()
        assertEquals(0, scheduler.pendingCount())
        scheduler.advanceBy(300_000L)
        assertEquals(0, engine.stalledCalls)
    }

    private fun controllerWithWatchdog(
        scheduler: FakeStallScheduler,
        focus: FakeSessionFocus,
        engine: TtsSpeechEngine,
        speechRate: () -> Float = { 1f },
    ): TtsController =
        TtsController(
            audioFocus = focus,
            maxChunkLength = 4_000,
            speechRate = speechRate,
            clock = { scheduler.nowMs },
            stallWatchdogFactory = { onStall -> TtsPlaybackStallWatchdog(scheduler = scheduler, onStall = onStall) },
        ).also { it.attachEngine(engine) }
}

internal class FakeStallScheduler : TtsStallScheduler {
    private data class Task(
        val dueAtMs: Long,
        val action: () -> Unit,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    )

    var nowMs = 0L
        private set
    private val tasks = mutableListOf<Task>()

    override fun schedule(
        delayMs: Long,
        action: () -> Unit,
    ): TtsStallTimerHandle {
        val task = Task(nowMs + delayMs.coerceAtLeast(0L), action)
        tasks += task
        return TtsStallTimerHandle { task.cancelled.set(true) }
    }

    fun advanceBy(deltaMs: Long) {
        nowMs += deltaMs
        while (true) {
            val due =
                tasks
                    .filter { !it.cancelled.get() && it.dueAtMs <= nowMs }
                    .minByOrNull { it.dueAtMs } ?: break
            tasks.remove(due)
            due.action()
        }
    }

    fun pendingCount(): Int = tasks.count { !it.cancelled.get() }

    fun lastScheduledAction(): (() -> Unit)? = tasks.lastOrNull()?.action
}

internal class StallTrackingEngine(
    private val asyncAcceptance: Boolean = false,
    private val reportsConfirmedRate: Boolean = false,
    private val confirmedRate: Float? = null,
) : TtsSpeechEngine {
    private val delegate = FakeSessionEngine()
    override var onUtteranceAccepted: ((String) -> Unit)? = null
    private var onDoneCallback: ((String?) -> Unit)? = null
    var stalledCalls = 0
        private set

    override val reportsAsyncAcceptance: Boolean = asyncAcceptance
    override val reportsConfirmedSpeechRate: Boolean = reportsConfirmedRate

    val spoken get() = delegate.spoken

    override fun confirmedSpeechRateFor(utteranceId: String): Float? = confirmedRate

    fun accept(index: Int) {
        onUtteranceAccepted?.invoke(delegate.spoken[index].utteranceId)
    }

    fun start(index: Int) = delegate.start(index)

    fun complete(index: Int) = delegate.complete(index)

    fun completeId(id: String) {
        onDoneCallback?.invoke(id)
    }

    fun range(
        index: Int,
        start: Int,
        end: Int,
    ) = delegate.range(index, start, end)

    override fun setLanguage(locale: Locale): Int = delegate.setLanguage(locale)

    override fun setSpeechRate(rate: Float) = delegate.setSpeechRate(rate)

    override fun setCallbacks(
        onStart: (String?) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String?, Int) -> Unit,
        onRangeStart: (String?, Int, Int, Int) -> Unit,
        onStop: (String?, Boolean) -> Unit,
    ) {
        onDoneCallback = onDone
        delegate.setCallbacks(onStart, onDone, onError, onRangeStart, onStop)
    }

    override fun clearCallbacks() {
        onUtteranceAccepted = null
        onDoneCallback = null
        delegate.clearCallbacks()
    }

    override fun speak(
        text: String,
        utteranceId: String,
    ): Int = delegate.speak(text, utteranceId)

    override fun stop() = delegate.stop()

    override fun onPlaybackStalled() {
        stalledCalls += 1
    }
}
