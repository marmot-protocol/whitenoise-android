package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.audio.tts.TtsAudioFocus
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsSpeechEngine
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsPreferencesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Starts every persistence case from empty engine, rate, media-mix, timing and voice stores. */
    @Before
    fun clearPreferences() {
        listOf(
            TtsEnginePreferences.PREFERENCES_NAME,
            RATE_PREFERENCES,
            TtsMediaMixPreferences.PREFERENCES_NAME,
            TtsTimingPreferences.PREFERENCES_NAME,
            TtsVoicePreferences.PREFERENCES_NAME,
        ).forEach { prefs(it).edit().clear().commit() }
    }

    @Test
    fun selectedEnginePersistsAcrossInstances() {
        val preferences = TtsEnginePreferences(context)
        assertNull(preferences.selectedEngine())
        preferences.setSelectedEngine("  app.grapheneos.speechservices  ")
        assertEquals("app.grapheneos.speechservices", TtsEnginePreferences(context).selectedEngine())
    }

    /** Clearing the engine selection restores the system default engine. */
    @Test
    fun nullEngineSelectionRestoresSystemDefault() {
        val preferences = TtsEnginePreferences(context)
        preferences.setSelectedEngine("com.google.android.tts")
        preferences.setSelectedEngine(null)
        assertNull(TtsEnginePreferences(context).selectedEngine())
    }

    @Test
    fun presetRatesIncludeHighRatesAfterTwoX() {
        assertEquals(listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f, 3.0f), TtsRatePreferences.PRESET_RATES)
    }

    @Test
    fun highRateOverridesPersistAcrossReload() {
        val store = TtsRatePreferences(context)
        store.setRateOverride(2.5f)
        assertEquals(2.5f, store.rateOverride.value)
        assertEquals(2.5f, TtsRatePreferences(context).rateOverride.value)
        store.setRateOverride(3.0f)
        assertEquals(3.0f, store.rateOverride.value)
        assertEquals(3.0f, TtsRatePreferences(context).rateOverride.value)
    }

    @Test
    fun customRateBoundariesNormalizeAndPersistAcrossReload() {
        val store = TtsRatePreferences(context)
        store.setRateOverride(0.1f)
        assertEquals(0.1f, TtsRatePreferences(context).rateOverride.value)
        store.setRateOverride(1.26f)
        assertEquals(1.3f, store.rateOverride.value)
        assertEquals(1.3f, TtsRatePreferences(context).rateOverride.value)
        store.setRateOverride(10.0f)
        assertEquals(10.0f, TtsRatePreferences(context).rateOverride.value)
    }

    @Test
    fun invalidRatesDoNotReplaceTheCurrentOverride() {
        val store = TtsRatePreferences(context)
        store.setRateOverride(1.5f)
        store.setRateOverride(0.09f)
        store.setRateOverride(10.01f)
        store.setRateOverride(Float.NaN)
        assertEquals(1.5f, store.rateOverride.value)
        assertEquals(1.5f, TtsRatePreferences(context).rateOverride.value)
    }

    @Test
    fun storedCustomRatesNormalizeInsteadOfSnappingToAPreset() {
        prefs(RATE_PREFERENCES).edit().putFloat("rateOverride", 1.64f).commit()
        val reloaded = TtsRatePreferences(context)
        assertEquals(1.6f, reloaded.rateOverride.value)
        reloaded.setRateOverride(null)
        assertNull(reloaded.rateOverride.value)
    }

    /** Media mixing is opt-in and every preset stays a safe framework volume. */
    @Test
    fun mediaMixIsOptInAndPresetValuesStayInsideTheFrameworkRange() {
        val store = TtsMediaMixPreferences(context)
        assertFalse(store.state.value.enabled)
        assertTrue(TtsMediaMixVolume.entries.all { it.frameworkVolume in 0f..1f })
    }

    /** The media-mix enabled flag and its volume survive a reload together. */
    @Test
    fun mediaMixEnablementAndVolumePersistTogether() {
        val store = TtsMediaMixPreferences(context)
        store.setEnabled(true)
        store.setVolume(TtsMediaMixVolume.LOUD)
        val reloaded = TtsMediaMixPreferences(context).state.value
        assertTrue(reloaded.enabled)
        assertEquals(TtsMediaMixVolume.LOUD, reloaded.volume)
    }

    /** Malformed restored media-mix values leave mixing off and fall back to the medium volume. */
    @Test
    fun malformedRestoredMediaMixValuesCannotEnableMixingOrEscapePresetBounds() {
        prefs(TtsMediaMixPreferences.PREFERENCES_NAME)
            .edit()
            .putString("enabled", "true")
            .putInt("volume", 99)
            .commit()
        val restored = TtsMediaMixPreferences(context).state.value
        assertFalse(restored.enabled)
        assertEquals(TtsMediaMixVolume.MEDIUM, restored.volume)
    }

    /** Range verdicts are stored per engine and an engine never seen has none. */
    @Test
    fun timingVerdictsPersistPerEngineAcrossInstances() {
        TtsTimingPreferences(context).setRangeVerdict("com.a", true)
        TtsTimingPreferences(context).setRangeVerdict("com.b", false)
        val reloaded = TtsTimingPreferences(context)
        assertEquals(true, reloaded.rangeVerdict("com.a"))
        assertEquals(false, reloaded.rangeVerdict("com.b"))
        assertNull(reloaded.rangeVerdict("com.never.seen"))
    }

    /** The measured speech pace is stored per engine and survives a reload. */
    @Test
    fun timingPaceIsPersistedPerEngine() {
        TtsTimingPreferences(context).setMsPerUnitAt1x("com.a", 21.25)
        val reloaded = TtsTimingPreferences(context)
        assertEquals(21.25, reloaded.msPerUnitAt1x("com.a")!!, 0.001)
        assertNull(reloaded.msPerUnitAt1x("com.b"))
    }

    /** An empty engine key is ignored by both timing setters and reads back as nothing. */
    @Test
    fun emptyTimingEngineKeyIsNeverStoredOrRead() {
        val preferences = TtsTimingPreferences(context)
        preferences.setRangeVerdict("", true)
        preferences.setMsPerUnitAt1x("", 20.0)
        assertNull(preferences.rangeVerdict(""))
        assertNull(preferences.msPerUnitAt1x(""))
    }

    /** A zero or negative speech pace is not stored. */
    @Test
    fun nonPositiveTimingPaceIsRejected() {
        val preferences = TtsTimingPreferences(context)
        preferences.setMsPerUnitAt1x("com.a", 0.0)
        preferences.setMsPerUnitAt1x("com.a", -3.0)
        assertNull(preferences.msPerUnitAt1x("com.a"))
    }

    @Test
    fun voicesPersistIndependentlyPerEngineAndRestoreWhenReturning() {
        val store = TtsVoicePreferences(context)
        val first = TtsVoiceKey("engine.a", "Voice:A", "en-US")
        val second = TtsVoiceKey("engine.b", "Voice B", "fr-FR")
        store.setSelectedVoice("engine.a", first)
        store.setSelectedVoice("engine.b", second)
        val reloaded = TtsVoicePreferences(context)
        assertEquals(first, reloaded.selectedVoice("engine.a"))
        assertEquals(second, reloaded.selectedVoice("engine.b"))
    }

    /** A key for another engine is rejected; clearing one engine leaves the other. */
    @Test
    fun clearingOneVoiceEnginePreservesTheOtherAndMismatchedKeysAreRejected() {
        val store = TtsVoicePreferences(context)
        val first = TtsVoiceKey("engine.a", "Voice A", "en-US")
        val second = TtsVoiceKey("engine.b", "Voice B", "en-GB")
        store.setSelectedVoice("engine.a", first)
        store.setSelectedVoice("engine.b", second)
        store.setSelectedVoice("engine.a", second)
        assertEquals(first, store.selectedVoice("engine.a"))
        store.setSelectedVoice("engine.a", null)
        assertNull(TtsVoicePreferences(context).selectedVoice("engine.a"))
        assertEquals(second, TtsVoicePreferences(context).selectedVoice("engine.b"))
    }

    @Test
    fun malformedRestoredVoiceIsUnavailable() {
        prefs(TtsVoicePreferences.PREFERENCES_NAME)
            .edit()
            .putString("voice.engine.a", "999:short")
            .putInt("voice.engine.b", 4)
            .commit()
        val restored = TtsVoicePreferences(context)
        assertNull(restored.selectedVoice("engine.a"))
        assertNull(restored.selectedVoice("engine.b"))
    }

    /** Observing the OS rate caches updates, unregisters on cancel, and ignores late callbacks after cancel. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun observeSystemRateUpdatesFromSettingsAndIgnoresLateCallbacksAfterCancel() =
        runTest {
            val resolver = context.contentResolver
            val uri = Settings.Secure.getUriFor(Settings.Secure.TTS_DEFAULT_RATE)
            val observersBefore = shadowOf(resolver).getContentObservers(uri).toSet()
            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 150f)

            val store = TtsRatePreferences(context)
            val observed = mutableListOf<Float>()
            val collector =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    store.observeSystemRate().collect(observed::add)
                }

            val registered = shadowOf(resolver).getContentObservers(uri).filterNot { it in observersBefore }
            assertEquals(1, registered.size)
            assertEquals(listOf(1.5f), observed)
            assertEquals(1.5f, store.resolvedRate(), 0.001f)

            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 200f)
            registered.single().dispatchChange(false, uri)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(1.5f, 2.0f), observed)
            assertEquals(2.0f, store.resolvedRate(), 0.001f)

            // Queue a change callback, cancel before draining Main, then change the setting again.
            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 175f)
            registered.single().dispatchChange(false, uri)
            collector.cancel()
            assertEquals(observersBefore.size, shadowOf(resolver).getContentObservers(uri).size)
            shadowOf(Looper.getMainLooper()).idle()

            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 250f)
            assertEquals(2.5f, store.resolvedRate(), 0.001f)
        }

    /** A live OS System-rate change notifies the controller so prebuffered upcoming sentences adopt the new rate. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun liveSystemRateChangeRequeuesPrebufferedSpeechAtNextBoundary() =
        runTest {
            val resolver = context.contentResolver
            val uri = Settings.Secure.getUriFor(Settings.Secure.TTS_DEFAULT_RATE)
            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 150f)

            val store = TtsRatePreferences(context)
            val engine = RateRecordingEngine()
            val controller =
                TtsController(
                    audioFocus = AlwaysGrantedFocus,
                    maxChunkLength = 4_000,
                    speechRate = store::resolvedRate,
                )
            controller.attachEngine(engine)

            var lastObserved: Float? = null
            val collector =
                launch(UnconfinedTestDispatcher(testScheduler)) {
                    store.observeSystemRate().collect { rate ->
                        val previous = lastObserved
                        lastObserved = rate
                        if (previous != null && previous != rate) controller.onSpeechRateChanged()
                    }
                }

            assertTrue(controller.speak("First. Second. Third.", Locale.US))
            assertEquals(listOf(1.5f, 1.5f, 1.5f), engine.appliedRates.map { it.second })

            Settings.Secure.putFloat(resolver, Settings.Secure.TTS_DEFAULT_RATE, 200f)
            shadowOf(resolver).getContentObservers(uri).forEach { it.dispatchChange(false, uri) }
            shadowOf(Looper.getMainLooper()).idle()

            engine.complete(0)
            assertEquals(listOf(2.0f, 2.0f), engine.appliedRates.takeLast(2).map { it.second })
            collector.cancel()
        }

    private class RateRecordingEngine : TtsSpeechEngine {
        val appliedRates = mutableListOf<Pair<String, Float>>()
        private var doneCallback: ((String?) -> Unit)? = null
        private var latestRate = 1.0f

        override fun setLanguage(locale: Locale): Int = TextToSpeech.LANG_AVAILABLE

        override fun setSpeechRate(rate: Float) {
            latestRate = rate
        }

        override fun setCallbacks(
            onStart: (String?) -> Unit,
            onDone: (String?) -> Unit,
            onError: (String?, Int) -> Unit,
            onRangeStart: (String?, Int, Int, Int) -> Unit,
            onStop: (String?, Boolean) -> Unit,
        ) {
            doneCallback = onDone
        }

        override fun clearCallbacks() {
            doneCallback = null
        }

        override fun speak(
            text: String,
            utteranceId: String,
        ): Int {
            appliedRates += utteranceId to latestRate
            return TextToSpeech.SUCCESS
        }

        override fun stop() = Unit

        fun complete(index: Int) {
            doneCallback?.invoke(appliedRates[index].first)
        }
    }

    private object AlwaysGrantedFocus : TtsAudioFocus {
        override fun acquire(
            onFocusLoss: () -> Unit,
            onOwnerSurrender: () -> Unit,
        ): Boolean = true

        override fun release() = Unit
    }

    private fun prefs(name: String) = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private companion object {
        /** TtsRatePreferences keeps its file name private. */
        const val RATE_PREFERENCES = "whitenoise.tts_rate"
    }
}
