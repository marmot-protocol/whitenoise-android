package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Verifies offline voice identity consistency (duplicate keys, unverified-route identity matching,
 * and empty subsequent catalogues) and framework-confirmed playback speed reporting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AndroidTtsOfflineEnforcementTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun perUtteranceCatalogueRejectsDuplicateKeyOfflineAndNetworkPair() {
        val offline = voice("Shared", Locale.US, quality = 300)
        val network = voice("Shared", Locale.US, quality = 500, networkRequired = true)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(offline), currentVoice = offline)
        var catalogueVoices: Collection<Voice> = listOf(offline)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.Listed(catalogueVoices) },
                handOff = Executor(Runnable::run),
            )
        val errors = mutableListOf<Pair<String?, Int>>()
        engine.setCallbacks({}, {}, { id, code -> errors += id to code }, { _, _, _, _ -> }, { _, _ -> })

        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        // Now the catalogue mutates to list both an offline and a network copy under the same key.
        catalogueVoices = listOf(offline, network)
        engine.speak("Private text.", "u0")

        assertTrue("ambiguous duplicate key must be refused before reaching TTS", tts.spoken.isEmpty())
        assertEquals(listOf("u0" to TextToSpeech.ERROR), errors)
    }

    /** With only the saved key known, a current voice that does not match it is refused on the unverified route. */
    @Test
    fun unverifiedRouteRefusesOfflineVoiceWhenIdentityDoesNotMatchAppliedKey() {
        val applied = voice("AppliedOffline", Locale.US, quality = 400)
        val differentOffline = voice("OtherOffline", Locale.US, quality = 300)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(applied), currentVoice = applied)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.EngineUnverified },
                handOff = Executor(Runnable::run),
                // No language change, so no applied voice is known and the check asks for the current one.
                initialVoiceKey = TtsVoiceKey("engine.a", "AppliedOffline", "en-US"),
            )
        val errors = mutableListOf<Pair<String?, Int>>()
        engine.setCallbacks({}, {}, { id, code -> errors += id to code }, { _, _, _, _ -> }, { _, _ -> })

        engine.speak("Matches applied.", "u0")
        assertEquals(listOf("u0"), tts.spoken)
        tts.listener?.onDone("u0")

        // Engine silently swapped to a different offline voice without matching the applied key.
        tts.activeVoice = differentOffline
        engine.speak("Mismatched voice.", "u1")
        assertEquals(listOf("u0"), tts.spoken)
        assertEquals(listOf("u1" to TextToSpeech.ERROR), errors)
    }

    @Test
    fun unverifiedRouteRefusesOfflineVoiceWhenDuplicateNetworkKeyAppearsInPlaybackVoices() {
        val offline = voice("Shared", Locale.US, quality = 400, networkRequired = false)
        val networkDuplicate = voice("Shared", Locale.US, quality = 500, networkRequired = true)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(offline), currentVoice = offline)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.EngineUnverified },
                handOff = Executor(Runnable::run),
            )
        val errors = mutableListOf<Pair<String?, Int>>()
        engine.setCallbacks({}, {}, { id, code -> errors += id to code }, { _, _, _, _ -> }, { _, _ -> })

        assertEquals(TextToSpeech.LANG_AVAILABLE, engine.setLanguage(Locale.US))
        engine.speak("Unique offline.", "u0")
        assertEquals(listOf("u0"), tts.spoken)
        tts.listener?.onDone("u0")

        // After selection, a duplicate network voice with the same (name, locale) appears on the playback connection.
        tts.availableVoices = mutableSetOf(offline, networkDuplicate)
        engine.speak("Ambiguous duplicate.", "u1")
        assertEquals("ambiguous unverified route must fail closed", listOf("u0"), tts.spoken)
        assertEquals(listOf("u1" to TextToSpeech.ERROR), errors)
    }

    @Test
    fun emptySubsequentCatalogueNeverRelaxesOfflineEnforcement() {
        val networkOnly = voice("Cloud", Locale.US, quality = 500, networkRequired = true)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(networkOnly), currentVoice = networkOnly)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = false,
                handOff = Executor(Runnable::run),
            )
        val errors = mutableListOf<Pair<String?, Int>>()
        engine.setCallbacks({}, {}, { id, code -> errors += id to code }, { _, _, _, _ -> }, { _, _ -> })

        // First setLanguage sees network-only voices -> refuses and latches mandatory offline enforcement.
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, engine.setLanguage(Locale.US))

        // Subsequent setLanguage sees an empty catalogue -> must STILL refuse, never relax enforcement.
        tts.availableVoices = mutableSetOf()
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, engine.setLanguage(Locale.US))
        engine.speak("Must not speak.", "u0")

        assertTrue(tts.spoken.isEmpty())
        assertEquals(listOf("u0" to TextToSpeech.ERROR), errors)
    }

    @Test
    fun handleRequiresOfflineVoiceWhenDiscoveryReturnedOnlyUnavailableOptions() {
        val networkOnly = voice("Cloud", Locale.US, quality = 500, networkRequired = true)
        val resolution =
            TtsEngineResolver.resolveVoiceSelection("engine.a", Locale.US, listOf(networkOnly), requestedKey = null)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(), currentVoice = networkOnly)
        val handle =
            TtsEngineHandle(
                textToSpeech = tts,
                enginePackage = "engine.a",
                trust = EngineTrust.Unknown,
                voiceResolution = resolution,
                reportedVoiceCatalogue = true,
            )

        assertTrue(handle.requiresOfflineVoice())
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = handle.enginePackage,
                requireOfflineVoice = handle.requiresOfflineVoice(),
                handOff = Executor(Runnable::run),
            )
        assertEquals(TextToSpeech.LANG_NOT_SUPPORTED, engine.setLanguage(Locale.US))
        handle.release()
    }

    @Test
    fun appliedPlaybackSpeedReflectsOnlyFrameworkAcceptedRate() {
        val offline = voice("Offline", Locale.US, quality = 300)
        val tts = ScriptedTts(context, initialVoices = mutableSetOf(offline), currentVoice = offline)
        val engine =
            AndroidTtsSpeechEngine(
                textToSpeech = tts,
                enginePackage = "engine.a",
                requireOfflineVoice = true,
                voiceCatalogue = TtsVoiceCatalogue { TtsVoiceRead.Listed(listOf(offline)) },
                handOff = Executor(Runnable::run),
            )
        var requestedRate = 1.5f
        val controller = TtsController(audioFocus = FakeSessionFocus(), speechRate = { requestedRate })
        controller.attachEngine(engine)

        assertTrue(controller.speak("First sentence. Second sentence.", Locale.US))
        assertEquals(1.5f, controller.appliedPlaybackSpeed.value, 0.001f)
        val firstId = tts.spoken.first()
        tts.listener?.onStart(firstId)
        assertEquals(1.5f, controller.appliedPlaybackSpeed.value, 0.001f)

        // Request a new rate, but make the framework reject setSpeechRate.
        requestedRate = 2.0f
        tts.speechRateStatus = TextToSpeech.ERROR
        controller.onSpeechRateChanged()
        tts.listener?.onDone(firstId)

        val secondId = tts.spoken.last()
        tts.listener?.onStart(secondId)
        assertEquals("rejected rate must not be published as applied speed", 0f, controller.appliedPlaybackSpeed.value)
    }

    private fun voice(
        name: String,
        locale: Locale,
        quality: Int,
        networkRequired: Boolean = false,
    ) = Voice(name, locale, quality, 100, networkRequired, emptySet())

    private class ScriptedTts(
        context: Context,
        initialVoices: MutableSet<Voice>,
        currentVoice: Voice,
    ) : TextToSpeech(context, {}) {
        var availableVoices: MutableSet<Voice> = initialVoices
        var activeVoice: Voice = currentVoice
        var speechRateStatus: Int = SUCCESS
        var listener: UtteranceProgressListener? = null
        val spoken = mutableListOf<String>()

        override fun setLanguage(locale: Locale?): Int = LANG_AVAILABLE

        override fun getVoices(): MutableSet<Voice> = availableVoices

        override fun getVoice(): Voice = activeVoice

        override fun setVoice(voice: Voice?): Int {
            voice?.let { activeVoice = it }
            return SUCCESS
        }

        override fun setSpeechRate(speechRate: Float): Int = speechRateStatus

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int {
            this.listener = listener
            return SUCCESS
        }

        override fun speak(
            text: CharSequence?,
            queueMode: Int,
            params: Bundle?,
            utteranceId: String?,
        ): Int {
            utteranceId?.let(spoken::add)
            return SUCCESS
        }

        override fun stop(): Int = SUCCESS
    }
}
