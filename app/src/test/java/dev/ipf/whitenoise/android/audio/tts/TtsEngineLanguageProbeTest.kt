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

/** Pins discovery's one question about the device language, asked while the playback connection is fresh. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsEngineLanguageProbeTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    private val deviceLocale: Locale
        get() = context.resources.configuration.locales[0]

    /** An engine that does not support the device language keeps its connection and records that language. */
    @Test
    fun engineWithoutAVoiceForTheDeviceLanguageIsRecorded() {
        val playback = connection().apply { unsupportedLanguages = setOf(deviceLocale.language) }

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

    /** An engine that supports the device language records nothing, even if it lacks another language. */
    @Test
    fun engineWithAVoiceForTheDeviceLanguageRecordsNothing() {
        val playback = connection().apply { unsupportedLanguages = setOf(Locale.FRENCH.language) }

        val result = resolve(playback)

        assertNull(result.languageWithoutVoice)
        assertFalse(result.lacksVoiceFor(deviceLocale))
        assertFalse(result.lacksVoiceFor(Locale.FRENCH))
        result.handle?.release()
    }

    /** A support query that throws records nothing and still yields a usable connection. */
    @Test
    fun failedLanguageQueryKeepsTheEngineUsable() {
        val playback = connection().apply { languageQueryFailure = IllegalStateException("binder died") }

        val result = resolve(playback)

        assertTrue(result.hasUsableEngine)
        assertSame(playback, result.handle?.textToSpeech)
        assertNull(result.languageWithoutVoice)
        result.handle?.release()
    }

    /** A playback connection with one installed offline voice in the device language. */
    private fun connection() = CountingVoiceTextToSpeech(Voice("Offline", deviceLocale, 300, 100, false, emptySet()))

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
