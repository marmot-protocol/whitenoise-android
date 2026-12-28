package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Covers bounded framework stop IPC, hung-catalogue Retry quarantine, and concurrent catalogue waiter races. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsCatalogueRecoveryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val offlineVoice =
        Voice("offline", Locale.US, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())

    @Test
    fun pauseAndStopReturnPromptlyAndReleaseMonitorWhenFrameworkStopItselfWedges() {
        verifyWedgedStop("pause") { controller ->
            controller.pause()
            assertTrue(controller.state.value is TtsState.Paused)
        }
        verifyWedgedStop("stop") { controller ->
            controller.stop()
            assertTrue(controller.state.value is TtsState.Idle)
        }
    }

    @Test
    fun transportRetryReplacesEngineQuarantinedByHungCatalogueOpen() {
        val releaseBind = CountDownLatch(1)
        val openThread = Executors.newSingleThreadExecutor()
        val handOffWorker = Executors.newSingleThreadExecutor()
        val catalogue =
            hungCatalogue(openThread, readyTimeoutMs = 40L) {
                releaseBind.await(5, TimeUnit.SECONDS)
                object : TextToSpeech(context, {}) {}
            }
        val health = TtsConnectionHealth().apply { observeCatalogueAbandoned(catalogue::hasAbandonedOpen) }
        val poisonedEngine =
            AndroidTtsSpeechEngine(
                textToSpeech = ImmediateTts(context, offlineVoice),
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = catalogue,
                connectionHealth = health,
                handOff = handOffWorker,
            )
        val freshEngine = FakeSessionEngine()
        val controller = TtsController(audioFocus = FakeSessionFocus())
        controller.attachEngine(poisonedEngine, "engine.a")
        var recoveries = 0
        controller.onRecoverQuarantinedEngine = {
            recoveries += 1
            controller.attachEngine(freshEngine, "engine.fresh")
            controller.speak("First sentence.", Locale.US)
        }
        try {
            assertTrue(controller.speak("First sentence.", Locale.US))
            awaitPaused(controller)
            assertTrue("hung catalogue refusal must quarantine poisoned engine", poisonedEngine.isQuarantined)
            assertTrue(health.stalled)

            controller.resume()
            assertEquals("Transport Retry must trigger quarantined recovery", 1, recoveries)
            assertTrue(controller.state.value is TtsState.Speaking)
            assertTrue(freshEngine.spoken.any { "First sentence." in it.text })
        } finally {
            releaseBind.countDown()
            catalogue.release()
            openThread.shutdownNow()
            handOffWorker.shutdownNow()
        }
    }

    @Test
    fun interruptedSiblingWaiterNeverDoubleClosesAndAbandonsCleanly() {
        val bindStarted = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val lateClosed = CountDownLatch(1)
        val shutdownCount = AtomicInteger(0)
        val openPool = Executors.newSingleThreadExecutor()
        val waiter1 = Executors.newSingleThreadExecutor()
        val catalogue =
            hungCatalogue(openPool, readyTimeoutMs = 500L) { listener ->
                bindStarted.countDown()
                releaseBind.await(5, TimeUnit.SECONDS)
                listener.onInit(TextToSpeech.SUCCESS)
                ShutdownCountingTts(context, offlineVoice, shutdownCount, lateClosed)
            }
        try {
            val firstResult = waiter1.submit<TtsVoiceRead> { catalogue.read() }
            assertTrue(bindStarted.await(5, TimeUnit.SECONDS))

            val waiter2Entered = CountDownLatch(1)
            val waiter2Result = arrayOf<TtsVoiceRead?>(null)
            val waiter2Thread =
                Thread {
                    waiter2Entered.countDown()
                    waiter2Result[0] = catalogue.read()
                }.apply { start() }
            assertTrue(waiter2Entered.await(5, TimeUnit.SECONDS))
            waiter2Thread.interrupt()
            waiter2Thread.join(2_000L)

            assertSame(TtsVoiceRead.Unreadable, waiter2Result[0])
            releaseBind.countDown()
            assertSame(TtsVoiceRead.Unreadable, firstResult.get(5, TimeUnit.SECONDS))
            assertTrue(lateClosed.await(5, TimeUnit.SECONDS))
            assertFalse(catalogue.hasAbandonedOpen)
            assertEquals("abandoned sibling open must close late connection once", 1, shutdownCount.get())
        } finally {
            releaseBind.countDown()
            catalogue.release()
            waiter1.shutdownNow()
            openPool.shutdownNow()
        }
    }

    private fun hungCatalogue(
        openThread: java.util.concurrent.Executor,
        readyTimeoutMs: Long,
        createTts: (TextToSpeech.OnInitListener) -> TextToSpeech,
    ): ConnectedTtsVoiceCatalogue =
        ConnectedTtsVoiceCatalogue(
            context = context,
            factory = TtsFactory { _, listener, _ -> createTts(listener) },
            enginePackage = "engine.a",
            fallbackEngines = { setOf("engine.a") },
            readyTimeoutMs = readyTimeoutMs,
            closeOn = Runnable::run,
        ).apply { openOn = openThread }

    /** Suspends on the controller's state until it reaches [TtsState.Paused], failing after a bounded timeout. */
    private fun awaitPaused(controller: TtsController) {
        val paused =
            runBlocking {
                withTimeoutOrNull(TimeUnit.SECONDS.toMillis(5)) { controller.state.first { it is TtsState.Paused } }
            }
        assertTrue("hung catalogue refusal must reach recoverable Paused", paused is TtsState.Paused)
    }

    private fun verifyWedgedStop(
        label: String,
        action: (TtsController) -> Unit,
    ) {
        val speakDone = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val tts =
            ImmediateTts(
                context = context,
                offlineVoice = offlineVoice,
                onSpeak = { speakDone.countDown() },
                onStop = {
                    stopEntered.countDown()
                    releaseStop.await(5, TimeUnit.SECONDS)
                },
            )
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.wedged.stop",
                requireOfflineVoice = false,
                handOff = worker,
            )
        val controller = TtsController(audioFocus = FakeSessionFocus()).apply { attachEngine(engine) }
        try {
            assertTrue(controller.speak("First sentence.", Locale.US))
            assertTrue(speakDone.await(5, TimeUnit.SECONDS))

            val actionDone = CountDownLatch(1)
            Thread {
                action(controller)
                actionDone.countDown()
            }.start()
            assertTrue("$label entered wedged framework stop()", stopEntered.await(2, TimeUnit.SECONDS))
            assertTrue("$label must return promptly when stop() wedges", actionDone.await(1, TimeUnit.SECONDS))
            assertTrue("wedged stop() must quarantine engine on $label", engine.isQuarantined)
            // Verify TtsController monitor is unlocked immediately for subsequent callers.
            assertTrue(controller.queuedMessageIds().size <= 1)
        } finally {
            releaseStop.countDown()
            worker.shutdownNow()
        }
    }

    private class ImmediateTts(
        context: Context,
        private val offlineVoice: Voice,
        private val onSpeak: () -> Unit = {},
        private val onStop: () -> Unit = {},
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
        ): Int {
            onSpeak()
            return SUCCESS
        }

        override fun stop(): Int {
            onStop()
            return SUCCESS
        }
    }

    private class ShutdownCountingTts(
        context: Context,
        private val offlineVoice: Voice,
        private val shutdownCount: AtomicInteger,
        private val lateClosed: CountDownLatch,
    ) : TextToSpeech(context, {}) {
        override fun getVoices(): MutableSet<Voice> = mutableSetOf(offlineVoice)

        override fun shutdown() {
            shutdownCount.incrementAndGet()
            lateClosed.countDown()
        }
    }
}
