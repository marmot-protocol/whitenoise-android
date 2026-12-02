package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class TtsStalledStartTest {
    /** A held language read and superseded starts leave the speech preparation pool available. */
    @Test
    fun heldLanguageReadDoesNotTakeTheWorkersNeededByNewStarts() =
        runBlocking {
            val voice = Voice("Offline", Locale.US, 300, 100, false, emptySet())
            val release = CountDownLatch(1)
            val tts = CountingVoiceTextToSpeech(voice).apply { voicesGate = release }
            Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { preparation ->
                val controller = TtsController(audioFocus = FakeSessionFocus(), preparationDispatcher = preparation)
                controller.attachEngine(AndroidTtsSpeechEngine(tts, enginePackage = "engine.a"))
                val entries = listOf(TtsSpeakableEntry(senderKey = "", senderDisplayName = "", text = "Start."))
                val first =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        controller.speakAsync(entries, Locale.US) { true }
                    }
                try {
                    assertTrue(withContext(Dispatchers.IO) { tts.voicesStarted.await(2, TimeUnit.SECONDS) })
                    val second =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            controller.speakAsync(entries, Locale.US) { true }
                        }
                    yield()
                    val third =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            controller.speakAsync(entries, Locale.US) { true }
                        }

                    val probe = async(start = CoroutineStart.UNDISPATCHED) { withContext(preparation) { Unit } }
                    withTimeout(1_000) { probe.await() }
                    assertFalse(withTimeout(1_000) { second.await() })
                    controller.stop()
                    assertFalse(withTimeout(1_000) { third.await() })
                    assertFalse("The held lookup timed out before the waiters returned", tts.voicesGateTimedOut)
                } finally {
                    release.countDown()
                }
                assertFalse(first.await())
                assertTrue(tts.spokenIds.isEmpty())
            }
        }
}
