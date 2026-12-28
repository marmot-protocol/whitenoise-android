package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TtsVoiceResolverTest {
    private val context: Context
        get() = RuntimeEnvironment.getApplication().applicationContext

    /** Keeps unavailable same-language voices visible with explicit reasons. */
    @Test
    fun voiceCatalogKeepsUnavailableSameLanguageVoicesVisibleButUnselectable() {
        val installed = voice("Installed", Locale.US, quality = 300)
        val missing =
            voice(
                "Missing",
                Locale.UK,
                quality = 400,
                features = setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED),
            )
        val network = voice("Network", Locale.CANADA, quality = 500, networkRequired = true)
        val unrelated = voice("French", Locale.FRANCE, quality = 500)

        val result =
            TtsEngineResolver.resolveVoiceSelection(
                enginePackage = "engine.a",
                locale = Locale.US,
                voices = listOf(installed, missing, network, unrelated),
                requestedKey = null,
            )

        assertEquals(listOf("Network", "Missing", "Installed"), result.options.map { it.label })
        assertTrue(result.options.single { it.label == "Installed" }.selectable)
        assertEquals(
            TtsVoiceUnavailableReason.NotInstalled,
            result.options.single { it.label == "Missing" }.unavailableReason,
        )
        assertEquals(
            TtsVoiceUnavailableReason.RequiresNetwork,
            result.options.single { it.label == "Network" }.unavailableReason,
        )
    }

    /** Requires exact engine, name, and locale identity for a saved choice. */
    @Test
    fun exactUniqueOfflineVoiceResolvesWithoutFuzzyEngineOrLocaleMatching() {
        val selected = voice("Alice", Locale.US, quality = 300)
        val voices = listOf(selected, voice("Alice", Locale.UK, quality = 400))
        val exact = TtsVoiceKey("engine.a", "Alice", "en-US")

        assertSame(
            selected,
            TtsEngineResolver.resolveVoiceSelection("engine.a", Locale.US, voices, exact).preferredVoice,
        )
        assertNull(
            TtsEngineResolver
                .resolveVoiceSelection(
                    "engine.a",
                    Locale.US,
                    voices,
                    exact.copy(enginePackage = "engine.b"),
                ).preferredVoice,
        )
        assertNull(
            TtsEngineResolver
                .resolveVoiceSelection(
                    "engine.a",
                    Locale.US,
                    voices,
                    exact.copy(localeTag = "en-CA"),
                ).preferredVoice,
        )
    }

    /** Treats duplicate stable keys as ambiguous rather than choosing by quality. */
    @Test
    fun duplicateStableKeysAreAmbiguousAndNeverResolve() {
        val first = voice("Duplicate", Locale.US, quality = 300)
        val second = voice("Duplicate", Locale.US, quality = 500)
        val key = TtsVoiceKey("engine.a", "Duplicate", "en-US")

        val result =
            TtsEngineResolver.resolveVoiceSelection("engine.a", Locale.US, listOf(first, second), key)

        assertNull(result.preferredVoice)
        assertTrue(result.options.all { it.unavailableReason == TtsVoiceUnavailableReason.Ambiguous })
    }

    /** Rejects a duplicate key even when only one copy happens to be offline. */
    @Test
    fun mixedAvailabilityDuplicateKeyStillCannotResolve() {
        val offline = voice("Duplicate", Locale.US, quality = 300)
        val network = voice("Duplicate", Locale.US, quality = 500, networkRequired = true)
        val key = TtsVoiceKey("engine.a", "Duplicate", "en-US")

        val result =
            TtsEngineResolver.resolveVoiceSelection("engine.a", Locale.US, listOf(offline, network), key)

        assertNull(result.preferredVoice)
        assertTrue(result.options.any { it.unavailableReason == TtsVoiceUnavailableReason.Ambiguous })
    }

    /** Automatic offline fallback skips ambiguous duplicate-key pairs and picks an unambiguous offline voice. */
    @Test
    fun automaticOfflineFallbackRejectsAmbiguousDuplicateKeys() {
        val dupOffline = voice("Duplicate", Locale.US, quality = 500)
        val dupNetwork = voice("Duplicate", Locale.US, quality = 400, networkRequired = true)
        val uniqueOffline = voice("Unique", Locale.US, quality = 200)

        val candidates =
            TtsEngineResolver.offlineVoiceCandidates(Locale.US, listOf(dupOffline, dupNetwork, uniqueOffline))
        assertEquals(listOf(uniqueOffline), candidates)

        var selected: Voice? = null
        val applied =
            TtsEngineResolver.applyResolvedVoice(
                enginePackage = "engine.a",
                locale = Locale.US,
                voices = listOf(dupOffline, dupNetwork, uniqueOffline),
                requestedKey = null,
                setVoice = {
                    selected = it
                    TextToSpeech.SUCCESS
                },
                currentVoice = { dupOffline },
            )
        assertSame(uniqueOffline, selected)
        assertEquals(TtsVoiceKey("engine.a", "Unique", "en-US"), applied.effectiveKey)

        // When only an ambiguous pair exists, even currentVoice() must not establish an effective offline key.
        val ambiguousOnly =
            TtsEngineResolver.applyResolvedVoice(
                enginePackage = "engine.a",
                locale = Locale.US,
                voices = listOf(dupOffline, dupNetwork),
                requestedKey = null,
                setVoice = { TextToSpeech.SUCCESS },
                currentVoice = { dupOffline },
            )
        assertNull(ambiguousOnly.effectiveKey)
    }

    /** Accepts an equivalent ISO-639-2 voice while excluding a different ISO-639-2 language. */
    @Test
    fun iso639EquivalentVoiceCodesResolveWithoutAdmittingOtherLanguages() {
        val english = voice("English ISO3", Locale.forLanguageTag("eng"), quality = 300)
        val french = voice("French ISO3", Locale.forLanguageTag("fra"), quality = 500)
        val englishKey = TtsVoiceKey("engine.a", "English ISO3", "eng")

        val result =
            TtsEngineResolver.resolveVoiceSelection(
                enginePackage = "engine.a",
                locale = Locale.US,
                voices = listOf(french, english),
                requestedKey = englishKey,
            )

        assertEquals(listOf("English ISO3"), result.options.map { it.label })
        assertSame(english, result.preferredVoice)
    }

    /** Discovers the device locale instead of inheriting an engine's stale language. */
    @Test
    fun initialVoiceCatalogUsesCurrentLocaleWhenEngineVoiceDiffers() =
        runTest {
            val previousLocale = Locale.getDefault()
            Locale.setDefault(Locale.US)
            try {
                val staleFrench = voice("French network", Locale.FRANCE, 500, networkRequired = true)
                val english = voice("English offline", Locale.US, 200)
                val factory = VoiceConfigurableTtsFactory(staleFrench, setOf(staleFrench, english))
                val resolver =
                    TtsEngineResolver(
                        context,
                        setupOn = Executor(Runnable::run),
                        shutdownOn = Executor(Runnable::run),
                        ttsFactory = factory,
                        engineCatalog =
                            FakeTtsEngineCatalog(
                                engines = listOf(engineInfo("com.google.android.tts", "Google")),
                                defaultEngine = "com.google.android.tts",
                            ),
                    )

                val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
                factory.completeInit(TextToSpeech.SUCCESS)
                val result = deferred.await()

                assertEquals(
                    listOf("English offline"),
                    result.handle
                        ?.voiceResolution
                        ?.options
                        ?.map { it.label },
                )
                assertSame(english, factory.instance.voice)
                result.handle?.release()
            } finally {
                Locale.setDefault(previousLocale)
            }
            Unit
        }

    /**
     * A playback connection that asks for no engine binds whichever engine Android names while it connects. If that
     * changes before the connection is labelled, the label may name an engine it never reached, so no second connection
     * may vouch for its voices and each check reads the playback connection instead.
     */
    @Test
    fun noCatalogueWhenTheBindableEnginesChangedWhilePlaybackConnected() =
        runTest {
            val handle = resolveWithBindable(setOf("engine.old"), setOf("engine.a"))
            try {
                assertNull(handle.voiceCatalogue)
            } finally {
                handle.release()
            }
        }

    /** When Android could bind only the labelled engine before and after the playback connection, a catalogue opens. */
    @Test
    fun catalogueOpensWhenThePlaybackEngineIsKnown() =
        runTest {
            val handle = resolveWithBindable(setOf("engine.a"), setOf("engine.a"))
            try {
                assertNotNull(handle.voiceCatalogue)
            } finally {
                handle.release()
            }
        }

    /**
     * Resolves Android's default engine, engine.a, with no package identity from the framework. [before] and [after]
     * are the engines Android could bind just before the playback connection exists and once it has started.
     */
    private suspend fun resolveWithBindable(
        before: Set<String>,
        after: Set<String>,
    ): TtsEngineHandle =
        coroutineScope {
            val offline = voice("Offline", Locale.US, quality = 300)
            val factory = VoiceConfigurableTtsFactory(offline, setOf(offline))
            val answers = ArrayDeque(listOf(before, after))
            val resolver =
                TtsEngineResolver(
                    context,
                    setupOn = Executor(Runnable::run),
                    shutdownOn = Executor(Runnable::run),
                    ttsFactory = factory,
                    engineCatalog =
                        UnverifiedTtsEngineCatalog(
                            listOf(engineInfo("engine.a", "A"), engineInfo("engine.old", "Old")),
                        ),
                    bindableEngines = { answers.removeFirstOrNull() ?: after },
                )
            val deferred = async(start = CoroutineStart.UNDISPATCHED) { resolver.resolve(null) }
            factory.completeInit(TextToSpeech.SUCCESS)
            requireNotNull(deferred.await().handle)
        }

    /** Builds deterministic voice fixtures without relying on the platform catalog. */
    private fun voice(
        name: String,
        locale: Locale,
        quality: Int,
        networkRequired: Boolean = false,
        features: Set<String> = emptySet(),
    ): Voice = Voice(name, locale, quality, 100, networkRequired, features)

    /** Builds one installed-engine catalog entry. */
    private fun engineInfo(
        name: String,
        label: String,
    ): TextToSpeech.EngineInfo =
        TextToSpeech.EngineInfo().apply {
            this.name = name
            this.label = label
        }

    private class FakeTtsEngineCatalog(
        private val engines: List<TextToSpeech.EngineInfo>,
        private val defaultEngine: String?,
    ) : TtsEngineCatalog {
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> = engines

        override fun defaultEnginePackage(tts: TextToSpeech): String? = defaultEngine

        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String? = requestedPackage ?: defaultEngine
    }

    /** Engine.a is Android's default, and like the real catalog it never reports which engine a connection reached. */
    private class UnverifiedTtsEngineCatalog(
        private val engines: List<TextToSpeech.EngineInfo>,
    ) : TtsEngineCatalog {
        /** The installed engines. */
        override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> = engines

        /** Android's default engine. */
        override fun defaultEnginePackage(tts: TextToSpeech): String = "engine.a"

        /** Never known, as on Android. */
        override fun connectedEnginePackage(
            tts: TextToSpeech,
            requestedPackage: String?,
        ): String? = null
    }

    private class VoiceConfigurableTtsFactory(
        private val currentVoice: Voice,
        private val voices: Set<Voice>,
    ) : TtsFactory {
        private var listener: TextToSpeech.OnInitListener? = null
        lateinit var instance: VoiceConfigurableTextToSpeech

        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech {
            this.listener = listener
            instance = VoiceConfigurableTextToSpeech(context, currentVoice, voices)
            return instance
        }

        /** Delivers the controlled framework initialization result. */
        fun completeInit(status: Int) {
            listener?.onInit(status)
        }
    }

    private class VoiceConfigurableTextToSpeech(
        context: Context,
        currentVoice: Voice,
        private val availableVoices: Set<Voice>,
    ) : TextToSpeech(context, {}) {
        private var activeVoice: Voice = currentVoice

        override fun getVoice(): Voice = activeVoice

        override fun getVoices(): MutableSet<Voice> = availableVoices.toMutableSet()

        override fun setVoice(voice: Voice?): Int {
            voice?.let { activeVoice = it }
            return TextToSpeech.SUCCESS
        }

        override fun setAudioAttributes(attributes: AudioAttributes?): Int = TextToSpeech.SUCCESS
    }
}
