package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Deterministic unit tests for silent stall recovery, quarantine/rebind, ordered drain, and bounded warm-up. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsPlaybackStallRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun acceptedSpeechWithNoCallbacksTransitionsToRecoverablePauseAtStartupDeadline() {
        val scheduler = FakeStallScheduler()
        val focus = FakeSessionFocus()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, focus, engine)

        assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))
        assertTrue(controller.state.value is TtsState.Speaking)
        val initialPassage = controller.state.value.passage

        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS - 1L)
        assertTrue(controller.state.value is TtsState.Speaking)

        scheduler.advanceBy(1L)
        val paused = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(0, paused.chunkIndex)
        assertEquals(initialPassage, paused.passage)
        assertEquals(0f, controller.appliedPlaybackSpeed.value)
        assertEquals(1, focus.releases)
        assertEquals(1, engine.stalledCalls)
    }

    @Test
    fun startedUtteranceWithNoTerminalCallbackRecoversAtScaledDeadlineAndAllowsRetry() {
        val scheduler = FakeStallScheduler()
        val focus = FakeSessionFocus()
        val engine = StallTrackingEngine()
        var rate = 0.5f
        val controller = controllerWithWatchdog(scheduler, focus, engine, speechRate = { rate })

        val longSentence = "Word ".repeat(40).trim() + "."
        assertTrue(controller.speak(longSentence, Locale.US))
        engine.start(0)

        val expectedDeadline = (longSentence.length * 250L / rate).toLong()
        scheduler.advanceBy(expectedDeadline - 1L)
        assertTrue(
            "must not false-trigger before conservative terminal deadline",
            controller.state.value is TtsState.Speaking,
        )

        scheduler.advanceBy(1L)
        val paused = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(0, paused.chunkIndex)
        assertEquals(0f, controller.appliedPlaybackSpeed.value)
        assertEquals(1, engine.stalledCalls)

        rate = 1.0f
        controller.resume()
        assertTrue(controller.state.value is TtsState.Speaking)
        assertEquals(0, controller.state.value.chunkIndex)
    }

    @Test
    fun outOfOrderBufferedCompletionDrainsInOrderAndWatchdogRecoversMissingPredecessor() {
        val scheduler = FakeStallScheduler()
        val engine = StallTrackingEngine()
        val controller = controllerWithWatchdog(scheduler, FakeSessionFocus(), engine)

        assertTrue(controller.speak("One. Two. Three. Four.", Locale.US))
        assertEquals(3, engine.spoken.size)

        // Chunk 1 finishes ahead of chunk 0: stay on chunk 0 and record buffered completion.
        engine.complete(1)
        assertEquals(0, (controller.state.value as TtsState.Speaking).chunkIndex)
        // Duplicate completion is inert.
        engine.complete(1)
        assertEquals(0, (controller.state.value as TtsState.Speaking).chunkIndex)

        // Chunk 0 completes -> drains buffered chunk 1 in order and advances to chunk 2, topping up chunk 3.
        engine.complete(0)
        assertEquals(2, (controller.state.value as TtsState.Speaking).chunkIndex)
        assertEquals(4, engine.spoken.size)

        // Chunk 3 finishes ahead of chunk 2 -> stays on chunk 2; if chunk 2 never finishes, watchdog recovers it.
        engine.complete(3)
        assertEquals(2, (controller.state.value as TtsState.Speaking).chunkIndex)
        scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS)
        val paused = controller.state.value as TtsState.Paused
        assertEquals(TtsError.Synthesis, paused.error)
        assertEquals(2, paused.chunkIndex)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun stallRecoveryMarksConnectionUnhealthyAndUnblocksPendingAwaitSilent() {
        val scheduler = FakeStallScheduler()
        val health = TtsConnectionHealth()
        val offline = Voice("Offline", Locale.US, 300, 100, false, emptySet())
        val tts = StallTts(context, offline)
        val enteredAwaitSilent = CountDownLatch(1)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.EngineUnverified },
                handOff = Executor(Runnable::run),
                connectionHealth = health,
            ).apply {
                setAwaitSilentHookForTesting { enteredAwaitSilent.countDown() }
            }
        val controller =
            TtsController(
                audioFocus = FakeSessionFocus(),
                stallWatchdogFactory = { onStall ->
                    TtsPlaybackStallWatchdog(scheduler = scheduler, onStall = onStall)
                },
            )
        controller.attachEngine(engine)

        assertTrue(controller.speak("Never finishes.", Locale.US))
        assertFalse(health.stalled)

        val executor = Executors.newSingleThreadExecutor()
        try {
            val waiting = executor.submit<Int> { engine.setLanguageWhenSilent(Locale.US) { true } }
            assertTrue("worker must reach awaitSilent boundary first", enteredAwaitSilent.await(5, TimeUnit.SECONDS))

            scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_STARTUP_TIMEOUT_MS)

            assertTrue(controller.state.value is TtsState.Paused)
            assertTrue("stalled connection must be flagged unhealthy for refresh", health.stalled)
            assertTrue("stalled adapter must be quarantined", engine.isQuarantined)
            assertEquals(
                "unblocked language change must refuse quarantined adapter",
                TextToSpeech.ERROR,
                waiting.get(5, TimeUnit.SECONDS),
            )
        } finally {
            engine.setAwaitSilentHookForTesting(null)
            executor.shutdownNow()
        }
    }

    @Test
    fun wedgedRealAdapterWorkerStallRecoversNonBlockingAndRetryRebindsFreshHandle() {
        val scheduler = FakeStallScheduler()
        val health = TtsConnectionHealth()
        val offline = Voice("Offline", Locale.US, 300, 100, false, emptySet())
        val speakEntered = CountDownLatch(1)
        val releaseWedgedSpeak = CountDownLatch(1)
        val wedgedTts =
            WedgedSpeakTts(
                context = context,
                offlineVoice = offline,
                onSpeakEntered = {
                    speakEntered.countDown()
                    releaseWedgedSpeak.await(10, TimeUnit.SECONDS)
                },
            )
        val worker = Executors.newSingleThreadExecutor()
        val wedgedEngine =
            AndroidTtsSpeechEngine(
                textToSpeech = wedgedTts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.Listed(listOf(offline)) },
                handOff = worker,
                connectionHealth = health,
            )
        val freshEngine = StallTrackingEngine()
        val focus = FakeSessionFocus()
        val controller = controllerWithWatchdog(scheduler, focus, wedgedEngine)
        var recoveryInvocations = 0
        controller.installFreshRecovery(freshEngine) { recoveryInvocations += 1 }
        try {
            assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))
            assertTrue("worker must enter wedged speak()", speakEntered.await(5, TimeUnit.SECONDS))
            scheduler.advanceBy(TtsPlaybackStallWatchdog.DEFAULT_HANDOFF_TIMEOUT_MS)

            val paused = controller.state.value as TtsState.Paused
            assertEquals(TtsError.Synthesis, paused.error)
            assertEquals(0, paused.sentenceIndexWithinMessage)
            assertTrue(wedgedEngine.isQuarantined && health.stalled)
            assertEquals(1, focus.releases)

            val speaksBeforeRetry = wedgedTts.speakCalls.get()
            controller.resume()
            assertEquals(1, recoveryInvocations)
            assertEquals(speaksBeforeRetry, wedgedTts.speakCalls.get())
            assertTrue(controller.state.value is TtsState.Speaking)
            assertEquals(0, controller.state.value.sentenceIndexWithinMessage)
            assertTrue(
                freshEngine.spoken
                    .first()
                    .text
                    .contains("First sentence"),
            )
        } finally {
            releaseWedgedSpeak.countDown()
            worker.shutdownNow()
        }
    }

    private fun TtsController.installFreshRecovery(
        freshEngine: TtsSpeechEngine,
        onRecovered: () -> Unit,
    ) {
        onRecoverQuarantinedEngine = {
            onRecovered()
            val paused = state.value as TtsState.Paused
            val queued = queuedMessagesSnapshot()
            val locale = requireNotNull(effectiveSpeechLocale)
            attachEngine(freshEngine, engineKey = "fresh")
            speak(
                entries =
                    queued.drop(paused.messageIndex).map { msg ->
                        TtsSpeakableEntry(
                            senderKey = msg.senderKey,
                            senderDisplayName = msg.senderDisplayName,
                            text = msg.chunks.joinToString(" ") { it.text },
                            messageIdHex = msg.messageIdHex,
                        )
                    },
                locale = locale,
                startSentenceIndex = paused.sentenceIndexWithinMessage,
            )
        }
    }

    @Test
    fun wedgedCatalogueWarmUpTimesOutWithoutBlockingAndClosesLateConnectionOnce() {
        val bindStarted = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val lateClosed = CountDownLatch(1)
        val shutdownCount = AtomicInteger(0)
        val factory =
            TtsFactory { _, _, _ ->
                bindStarted.countDown()
                releaseBind.await(5, TimeUnit.SECONDS)
                object : TextToSpeech(context, {}) {
                    override fun shutdown() {
                        shutdownCount.incrementAndGet()
                        lateClosed.countDown()
                    }
                }
            }
        val catalogue =
            ConnectedTtsVoiceCatalogue(
                context = context,
                factory = factory,
                enginePackage = "engine.a",
                fallbackEngines = { setOf("engine.a") },
                readyTimeoutMs = 40L,
                closeOn = Runnable::run,
            )
        val openThread = Executors.newSingleThreadExecutor()
        try {
            catalogue.openOn = openThread
            catalogue.warmUp()
            assertTrue("bind started before timing out", bindStarted.await(5, TimeUnit.SECONDS))
            assertSame(TtsVoiceRead.Unreadable, catalogue.read())

            releaseBind.countDown()
            assertTrue("late wedged connection must be closed automatically", lateClosed.await(5, TimeUnit.SECONDS))
            catalogue.release()
            assertEquals("single owner must close late connection exactly once", 1, shutdownCount.get())
        } finally {
            catalogue.release()
            openThread.shutdownNow()
        }
    }

    @Test
    fun pauseAndStopReturnImmediatelyAgainstPermanentlyWedgedHandoff() {
        withWedgedPlayback { controller, wedgedEngine ->
            val pauseDone = CountDownLatch(1)
            Thread {
                controller.pause()
                pauseDone.countDown()
            }.start()
            assertTrue("pause must not block on wedged speak() handoff", pauseDone.await(1, TimeUnit.SECONDS))
            assertTrue(controller.state.value is TtsState.Paused)
            assertTrue("wedged handoff must quarantine engine on pause", wedgedEngine.isQuarantined)
        }
        withWedgedPlayback { controller, wedgedEngine ->
            val stopDone = CountDownLatch(1)
            Thread {
                controller.stop()
                stopDone.countDown()
            }.start()
            assertTrue("stop must not block on wedged speak() handoff", stopDone.await(1, TimeUnit.SECONDS))
            assertTrue(controller.state.value is TtsState.Idle)
            assertTrue("wedged handoff must quarantine engine on stop", wedgedEngine.isQuarantined)
        }
    }

    @Test
    fun permanentlyHungCatalogueOpenMarksConnectionHealthStalledUntilReleased() {
        val bindStarted = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val lateClosed = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)
        val shutdownCount = AtomicInteger(0)
        val factory =
            TtsFactory { _, _, _ ->
                factoryCalls.incrementAndGet()
                bindStarted.countDown()
                releaseBind.await(5, TimeUnit.SECONDS)
                object : TextToSpeech(context, {}) {
                    override fun shutdown() {
                        shutdownCount.incrementAndGet()
                        lateClosed.countDown()
                    }
                }
            }
        val catalogue =
            ConnectedTtsVoiceCatalogue(
                context = context,
                factory = factory,
                enginePackage = "engine.a",
                fallbackEngines = { setOf("engine.a") },
                readyTimeoutMs = 40L,
                closeOn = Runnable::run,
            )
        val health = TtsConnectionHealth().apply { observeCatalogueAbandoned(catalogue::hasAbandonedOpen) }
        val openThread = Executors.newSingleThreadExecutor()
        try {
            catalogue.openOn = openThread
            assertSame(TtsVoiceRead.Unreadable, catalogue.read())
            assertTrue(bindStarted.await(5, TimeUnit.SECONDS))
            assertTrue("abandoned bind must surface via hasAbandonedOpen", catalogue.hasAbandonedOpen)
            assertTrue("abandoned bind must mark connectionHealth stalled", health.stalled)
            assertSame(TtsVoiceRead.Unreadable, catalogue.read())
            assertEquals("single-flight must prevent duplicate binds while hung", 1, factoryCalls.get())

            releaseBind.countDown()
            assertTrue(lateClosed.await(5, TimeUnit.SECONDS))
            assertFalse(catalogue.hasAbandonedOpen)
            assertFalse(health.stalled)
            assertEquals(1, shutdownCount.get())
        } finally {
            releaseBind.countDown()
            catalogue.release()
            openThread.shutdownNow()
        }
    }

    @Test
    fun concurrentCatalogueWaitersShareAdoptedConnectionWithoutClosingIt() {
        val offlineVoice = Voice("offline", Locale.US, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())
        val bindStarted = CountDownLatch(1)
        val secondWaiterEntered = CountDownLatch(2)
        val releaseBind = CountDownLatch(1)
        val factoryCalls = AtomicInteger(0)
        val shutdownCount = AtomicInteger(0)
        val factory =
            TtsFactory { _, listener, _ ->
                factoryCalls.incrementAndGet()
                bindStarted.countDown()
                releaseBind.await(5, TimeUnit.SECONDS)
                listener.onInit(TextToSpeech.SUCCESS)
                object : TextToSpeech(context, {}) {
                    override fun getVoices(): MutableSet<Voice> = mutableSetOf(offlineVoice)

                    override fun shutdown() {
                        shutdownCount.incrementAndGet()
                    }
                }
            }
        val catalogue =
            ConnectedTtsVoiceCatalogue(
                context = context,
                factory = factory,
                enginePackage = "engine.a",
                fallbackEngines = {
                    secondWaiterEntered.countDown()
                    setOf("engine.a")
                },
                readyTimeoutMs = 500L,
                closeOn = Runnable::run,
            )
        val pool = Executors.newFixedThreadPool(3)
        try {
            catalogue.openOn = pool
            val first = pool.submit<TtsVoiceRead> { catalogue.read() }
            assertTrue(bindStarted.await(5, TimeUnit.SECONDS))
            val second = pool.submit<TtsVoiceRead> { catalogue.read() }
            assertTrue(secondWaiterEntered.await(5, TimeUnit.SECONDS))

            releaseBind.countDown()
            assertTrue(first.get(5, TimeUnit.SECONDS) is TtsVoiceRead.Listed)
            assertTrue(second.get(5, TimeUnit.SECONDS) is TtsVoiceRead.Listed)
            assertEquals(1, factoryCalls.get())
            assertEquals("adopted connection must not be closed by sibling waiter", 0, shutdownCount.get())
            assertTrue(catalogue.read() is TtsVoiceRead.Listed)
            assertEquals(0, shutdownCount.get())
        } finally {
            releaseBind.countDown()
            catalogue.release()
            pool.shutdownNow()
        }
    }

    private fun withWedgedPlayback(block: (TtsController, AndroidTtsSpeechEngine) -> Unit) {
        val offlineVoice = Voice("offline", Locale.US, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())
        val speakEntered = CountDownLatch(1)
        val releaseSpeak = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val wedgedTts =
            WedgedSpeakTts(
                context = context,
                offlineVoice = offlineVoice,
                onSpeakEntered = {
                    speakEntered.countDown()
                    releaseSpeak.await(5, TimeUnit.SECONDS)
                },
            )
        val wedgedEngine =
            AndroidTtsSpeechEngine(
                textToSpeech = wedgedTts,
                enginePackage = "engine.wedged",
                requireOfflineVoice = false,
                handOff = worker,
            )
        val controller = controllerWithWatchdog(FakeStallScheduler(), FakeSessionFocus(), wedgedEngine)
        try {
            assertTrue(controller.speak("First sentence.", Locale.US))
            assertTrue(speakEntered.await(5, TimeUnit.SECONDS))
            block(controller, wedgedEngine)
        } finally {
            releaseSpeak.countDown()
            worker.shutdownNow()
        }
    }

    private fun controllerWithWatchdog(
        scheduler: FakeStallScheduler,
        focus: FakeSessionFocus,
        engine: TtsSpeechEngine,
        speechRate: () -> Float = { 1f },
    ): TtsController =
        TtsController(
            audioFocus = focus,
            speechRate = speechRate,
            stallWatchdogFactory = { onStall -> TtsPlaybackStallWatchdog(scheduler = scheduler, onStall = onStall) },
        ).also { it.attachEngine(engine) }

    private class StallTts(
        context: Context,
        private val offlineVoice: Voice,
    ) : TextToSpeech(context, {}) {
        override fun setLanguage(locale: Locale?): Int = LANG_AVAILABLE

        override fun getVoices(): MutableSet<Voice> = mutableSetOf(offlineVoice)

        override fun getVoice(): Voice = offlineVoice

        override fun setVoice(voice: Voice?): Int = SUCCESS

        override fun setSpeechRate(speechRate: Float): Int = SUCCESS

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int = SUCCESS

        override fun speak(
            text: CharSequence?,
            queueMode: Int,
            params: Bundle?,
            utteranceId: String?,
        ): Int = SUCCESS

        override fun stop(): Int = SUCCESS
    }

    private class WedgedSpeakTts(
        context: Context,
        private val offlineVoice: Voice,
        private val onSpeakEntered: () -> Unit,
        private val onStopEntered: () -> Unit = {},
    ) : TextToSpeech(context, {}) {
        val speakCalls = AtomicInteger(0)

        override fun setLanguage(locale: Locale?): Int = LANG_AVAILABLE

        override fun getVoices(): MutableSet<Voice> = mutableSetOf(offlineVoice)

        override fun getVoice(): Voice = offlineVoice

        override fun setVoice(voice: Voice?): Int = SUCCESS

        override fun setSpeechRate(speechRate: Float): Int = SUCCESS

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int = SUCCESS

        override fun speak(
            text: CharSequence?,
            queueMode: Int,
            params: Bundle?,
            utteranceId: String?,
        ): Int {
            speakCalls.incrementAndGet()
            onSpeakEntered()
            return SUCCESS
        }

        override fun stop(): Int {
            onStopEntered()
            return SUCCESS
        }
    }
}
