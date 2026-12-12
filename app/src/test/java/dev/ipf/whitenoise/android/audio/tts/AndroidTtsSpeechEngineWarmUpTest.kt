package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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

    /** Draining handOff after TtsStartPreflights commits its ticket still warms the catalogue. */
    @Test
    fun preflightCompletionAdvancingGenerationStillAllowsDeferredCatalogueWarmUp() {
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
        val generations = StalenessGuard()
        val lock = Any()
        val preflights = TtsStartPreflights(generations, Dispatchers.Unconfined, lock) {}
        val claim = synchronized(lock) { preflights.claim(engine, TtsAudioFocusMode.Full) }

        val ticket =
            runBlocking {
                preflights.ticket(
                    preflight = claim,
                    locale = Locale.US,
                    stillOwned = { true },
                    onUnsupported = {},
                    begin = {},
                )
            }

        assertNotNull(ticket)
        // Production advances the guard as soon as ticket() commits, expiring the preflight predicate.
        assertTrue(!generations.isCurrent(claim.generation))
        assertEquals(0, catalogue.warmUps.get())
        assertEquals(1, held.size)

        held.removeFirst().run()
        assertEquals(1, catalogue.warmUps.get())
        assertEquals(0, catalogue.reads.get())
    }

    /** Retiring or detaching the engine before handOff drains skips deferred catalogue warm-up. */
    @Test
    fun retiredOrDetachedEngineSkipsDeferredCatalogueWarmUp() {
        val offline = Voice("Offline", Locale.US, 300, 100, false, emptySet())

        val retiredTts = CountingVoiceTextToSpeech(offline)
        val retiredCatalogue = FakeCatalogue(listOf(offline))
        val retiredHeld = ArrayDeque<Runnable>()
        val retiredEngine =
            AndroidTtsSpeechEngine(
                retiredTts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = retiredCatalogue,
                handOff = Executor { retiredHeld.add(it) },
            )
        retiredEngine.setCallbacks({}, {}, { _, _ -> }, { _, _, _, _ -> }, { _, _ -> })
        runBlocking {
            assertEquals(TextToSpeech.LANG_AVAILABLE, retiredEngine.prepareLanguage(Locale.US) { true })
        }
        assertEquals(1, retiredHeld.size)
        retiredTts.listener?.onError("u1", TextToSpeech.ERROR_SERVICE)
        retiredHeld.removeFirst().run()
        assertEquals(0, retiredCatalogue.warmUps.get())

        val detachedTts = CountingVoiceTextToSpeech(offline)
        val detachedCatalogue = FakeCatalogue(listOf(offline))
        val detachedHeld = ArrayDeque<Runnable>()
        val detachedEngine =
            AndroidTtsSpeechEngine(
                detachedTts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = detachedCatalogue,
                handOff = Executor { detachedHeld.add(it) },
            )
        detachedEngine.setCallbacks({}, {}, { _, _ -> }, { _, _, _, _ -> }, { _, _ -> })
        runBlocking {
            assertEquals(TextToSpeech.LANG_AVAILABLE, detachedEngine.prepareLanguage(Locale.US) { true })
        }
        assertEquals(1, detachedHeld.size)
        detachedEngine.clearCallbacks()
        detachedHeld.removeFirst().run()
        assertEquals(0, detachedCatalogue.warmUps.get())
    }
}
