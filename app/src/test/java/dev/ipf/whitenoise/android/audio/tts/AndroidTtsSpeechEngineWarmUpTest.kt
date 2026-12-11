package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale
import java.util.concurrent.Executor

/** Verifies asynchronous catalogue pre-warming during [AndroidTtsSpeechEngine.prepareLanguage]. */
@RunWith(RobolectricTestRunner::class)
class AndroidTtsSpeechEngineWarmUpTest {
    /** Async language prep dispatches catalogue warm-up onto handOff only after an accepted, current start. */
    @Test
    fun prepareLanguageDispatchesCatalogueWarmUpOnHandOffOnlyWhenCurrent() {
        val offline = Voice("Offline", Locale.US, 300, 100, false, emptySet())
        val tts = CountingVoiceTextToSpeech(offline)
        val catalogue = FakeCatalogue(listOf(offline))
        val held = ArrayDeque<Runnable>()
        val engine =
            AndroidTtsSpeechEngine(
                tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = catalogue,
                handOff = Executor { held.add(it) },
            )

        runBlocking {
            assertEquals(TextToSpeech.ERROR, engine.prepareLanguage(Locale.US) { false })
            assertEquals(0, held.size)
            assertEquals(TextToSpeech.LANG_AVAILABLE, engine.prepareLanguage(Locale.US) { true })
        }

        // prepareLanguage returned without awaiting warmUp; running the handOff task performs it.
        assertEquals(0, catalogue.warmUps.get())
        assertEquals(1, held.size)
        held.removeFirst().run()
        assertEquals(1, catalogue.warmUps.get())
        assertEquals(0, catalogue.reads.get())
    }
}
