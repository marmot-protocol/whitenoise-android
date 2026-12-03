package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

/** Pins discovery's record of a device language that the connected engine's voice catalogue has no voice for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsEngineMissingLanguageTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    private val deviceLocale: Locale
        get() = Locale.getDefault()

    /** A catalogue with no voice in the device language keeps the connection and records that language. */
    @Test
    fun catalogueWithoutTheDeviceLanguageIsRecorded() {
        val playback = connection(Voice("French", Locale.FRANCE, 300, 100, false, emptySet()))

        val result = resolve(playback)

        val handle = checkNotNull(result.handle)
        assertSame(playback, handle.textToSpeech)
        assertEquals(deviceLocale, result.languageWithoutVoice)
        assertTrue(result.lacksVoiceFor(deviceLocale))
        assertTrue(result.lacksVoiceFor(Locale(deviceLocale.language, "ZZ")))
        assertFalse(result.lacksVoiceFor(Locale.FRENCH))
        assertFalse("a released handle vouches for no language", result.copy(handle = null).lacksVoiceFor(deviceLocale))
        assertEquals("discovery never sets a language", 1L, playback.languageStarted.count)
        handle.release()
    }

    /** Any catalogue entry in the device language, even one still to install, leaves the ordinary start in place. */
    @Test
    fun deviceLanguageVoiceStillToInstallRecordsNothing() {
        val notInstalled = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        val playback = connection(Voice("Pending", deviceLocale, 300, 100, false, notInstalled))

        val result = resolve(playback)

        assertNull(result.languageWithoutVoice)
        assertFalse(result.lacksVoiceFor(deviceLocale))
        result.handle?.release()
    }

    /** Discovery checks the language starts read in, even when the app's configured resource language differs. */
    @Test
    @Config(qualifiers = "de")
    fun discoveryChecksTheLanguageStartsReadIn() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            assertEquals(
                "de",
                context.resources.configuration.locales[0]
                    .language,
            )
            val playback = connection(Voice("German", Locale.GERMANY, 300, 100, false, emptySet()))

            val result = resolve(playback)

            assertEquals(Locale.US, result.languageWithoutVoice)
            assertFalse(result.lacksVoiceFor(Locale.GERMAN))
            result.handle?.release()
        } finally {
            Locale.setDefault(previous)
        }
    }

    /** A playback connection whose voice catalogue holds only [voice]. */
    private fun connection(voice: Voice) = CountingVoiceTextToSpeech(voice)

    /** Resolves [playback] through the real resolver as a verified, non-local engine. */
    private fun resolve(playback: TextToSpeech): TtsResolutionResult =
        runBlocking {
            TtsEngineResolver(
                context,
                ttsFactory = TtsFactory { _, listener, _ -> playback.also { listener.onInit(TextToSpeech.SUCCESS) } },
                engineCatalog = SingleEngineCatalog,
                bindableEngines = { setOf(ENGINE) },
            ).resolve(ENGINE)
        }

    /** One installed engine that Android reports as connected. */
    private object SingleEngineCatalog : TtsEngineCatalog {
        /** Lists only [ENGINE]. */
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> =
            listOf(
                TextToSpeech.EngineInfo().apply {
                    name = ENGINE
                    label = "Vendor"
                },
            )

        /** Android's default is [ENGINE]. */
        override fun defaultEnginePackage(tts: TextToSpeech): String = ENGINE

        /** The connection is verified as [ENGINE]. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String = ENGINE
    }

    private companion object {
        const val ENGINE = "test.vendor.reader"
    }
}
