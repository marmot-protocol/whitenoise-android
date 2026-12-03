package dev.ipf.whitenoise.android.audio.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume

enum class EngineTrust {
    Local,
    Unknown,
}

data class TtsEngineInfo(
    val packageName: String,
    val label: String,
    val trust: EngineTrust,
)

data class TtsEngineChoice(
    val defaultPackage: String?,
    val engines: List<TtsEngineInfo>,
) {
    val showEngineChooser: Boolean
        get() {
            if (engines.isEmpty()) return false
            val defaultInfo = engines.firstOrNull { it.packageName == defaultPackage }
            return defaultInfo?.trust != EngineTrust.Local
        }
}

data class TtsEngineHandle(
    val textToSpeech: TextToSpeech,
    val enginePackage: String,
    val trust: EngineTrust,
    val voiceResolution: TtsVoiceResolution = TtsVoiceResolution.Empty,
    val connectedPackageVerified: Boolean = false,
    private val openVoiceCatalogue: (() -> ConnectedTtsVoiceCatalogue)? = null,
    private val shutdownOn: Executor = playbackShutdownExecutor,
) {
    private val catalogue = lazy { openVoiceCatalogue?.invoke() }
    internal val connectionHealth = TtsConnectionHealth()

    /**
     * A second connection to this engine for per-sentence voice checks, opened on first use. Null when the playback
     * connection's engine is not known, so the checks read the playback connection itself.
     */
    val voiceCatalogue: TtsVoiceCatalogue?
        get() = catalogue.value

    /**
     * Shuts down the framework engine, and any catalogue connection it opened, when this handle is replaced. It returns
     * at once, even on the main thread: Android makes a shutdown wait for a voice read in flight on the same
     * connection, so the shutdown runs on [shutdownOn].
     */
    fun release() {
        if (catalogue.isInitialized()) catalogue.value?.release()
        shutdownOn.execute(textToSpeech::shutdown)
    }
}

/** Where a released playback connection shuts down, off the caller's thread. */
private val playbackShutdownExecutor: Executor = Dispatchers.IO.asExecutor()

/** Stable framework-independent identity for one engine voice. */
data class TtsVoiceKey(
    val enginePackage: String,
    val voiceName: String,
    val localeTag: String,
)

/** Why a discovered same-language voice cannot be selected offline. */
enum class TtsVoiceUnavailableReason {
    InvalidIdentity,
    NotInstalled,
    RequiresNetwork,
    Ambiguous,
}

/** One resolver-considered voice, including visible unavailable entries. */
data class TtsVoiceOption(
    val key: TtsVoiceKey,
    val label: String,
    val localeTag: String,
    val unavailableReason: TtsVoiceUnavailableReason?,
) {
    val selectable: Boolean
        get() = unavailableReason == null
}

/** Current catalog, saved choice, and actual effective offline voice. */
data class TtsVoiceResolution(
    val localeTag: String,
    val options: List<TtsVoiceOption>,
    val requestedKey: TtsVoiceKey?,
    val effectiveKey: TtsVoiceKey?,
    internal val preferredVoice: Voice? = null,
) {
    val isUsingRequestedVoice: Boolean
        get() = requestedKey != null && requestedKey == effectiveKey

    internal companion object {
        val Empty = TtsVoiceResolution("", emptyList(), null, null)
    }
}

data class TtsResolutionResult(
    val status: Int,
    val engines: List<TtsEngineInfo>,
    val defaultEnginePackage: String?,
    val handle: TtsEngineHandle?,
    /**
     * The device language [handle]'s engine reported no voice for, asked while its connection was fresh, or null.
     * Setting that language on a start retires the connection, so read-aloud refuses it up front instead. Only the
     * device language is asked, so other languages keep the ordinary start.
     */
    val languageWithoutVoice: Locale? = null,
) {
    val hasUsableEngine: Boolean
        get() = status == TextToSpeech.SUCCESS && engines.isNotEmpty()

    /** True when [handle] is attached and its engine has no voice for [locale]'s language. */
    fun lacksVoiceFor(locale: Locale): Boolean = handle != null && languageWithoutVoice?.matchesLanguage(locale) == true

    /** Projects the resolved catalog into the settings screen's engine choice. */
    fun engineChoice(): TtsEngineChoice =
        TtsEngineChoice(
            defaultPackage = defaultEnginePackage,
            engines = engines,
        )
}

fun interface TtsFactory {
    fun create(
        context: Context,
        listener: TextToSpeech.OnInitListener,
        engine: String?,
    ): TextToSpeech
}

class TtsEngineResolver(
    private val appContext: Context,
    private val ttsFactory: TtsFactory = DefaultTtsFactory,
    private val engineCatalog: TtsEngineCatalog = AndroidTtsEngineCatalog,
    private val initTimeoutMs: Long = TTS_INIT_TIMEOUT_MS,
    private val selectedVoice: (String) -> TtsVoiceKey? = { null },
    private val bindableEngines: () -> Set<String> = { androidBindableEnginePackages(appContext) },
) {
    private val speechAudioAttributes: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private val resolutionMutex = Mutex()

    /** Classifies an installed engine without treating unknown packages as trusted. */
    fun classify(packageName: String): EngineTrust =
        if (packageName in LOCAL_ENGINE_PACKAGES) {
            EngineTrust.Local
        } else {
            EngineTrust.Unknown
        }

    /**
     * Initializes one engine and returns its verified package, trust, and offline voices.
     * Only the initialization deadline becomes an unusable result; caller cancellation propagates.
     */
    suspend fun resolve(enginePackage: String? = null): TtsResolutionResult =
        resolutionMutex.withLock {
            try {
                withTimeout(initTimeoutMs) {
                    suspendCancellableCoroutine { cont ->
                        val initLock = Any()
                        var created: TextToSpeech? = null
                        var pendingStatus: Int? = null
                        var callbackHandled = false
                        var cancelled = false
                        // Read before the connection exists: Android picks the engine it binds while connecting.
                        val bindableBefore = runCatching(bindableEngines).getOrNull()

                        fun completeInit(
                            tts: TextToSpeech,
                            status: Int,
                        ) {
                            val result =
                                runCatching {
                                    if (status != TextToSpeech.SUCCESS) {
                                        tts.shutdown()
                                        unusableResolution(status)
                                    } else {
                                        buildResolution(tts, status, enginePackage, bindableBefore)
                                    }
                                }.getOrElse {
                                    tts.shutdown()
                                    unusableResolution(TextToSpeech.ERROR)
                                }
                            if (cont.isActive) {
                                cont.resume(result)
                            } else {
                                result.handle?.release()
                            }
                        }

                        val listener =
                            TextToSpeech.OnInitListener { status ->
                                val candidate =
                                    synchronized(initLock) {
                                        when {
                                            cancelled || callbackHandled -> null
                                            created == null -> {
                                                if (pendingStatus == null) pendingStatus = status
                                                null
                                            }
                                            else -> {
                                                callbackHandled = true
                                                created
                                            }
                                        }
                                    }
                                candidate?.let { completeInit(it, status) }
                            }

                        cont.invokeOnCancellation {
                            val candidate =
                                synchronized(initLock) {
                                    cancelled = true
                                    created
                                }
                            candidate?.shutdown()
                        }

                        val candidate =
                            try {
                                ttsFactory.create(appContext.applicationContext, listener, enginePackage)
                            } catch (_: Throwable) {
                                if (cont.isActive) cont.resume(unusableResolution(TextToSpeech.ERROR))
                                return@suspendCancellableCoroutine
                            }

                        val (cancelledAfterCreate, statusAfterCreate) =
                            synchronized(initLock) {
                                created = candidate
                                val status =
                                    if (!cancelled && !callbackHandled && pendingStatus != null) {
                                        callbackHandled = true
                                        pendingStatus
                                    } else {
                                        null
                                    }
                                cancelled to status
                            }
                        if (cancelledAfterCreate) {
                            candidate.shutdown()
                        } else {
                            statusAfterCreate?.let { completeInit(candidate, it) }
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                unusableResolution(TextToSpeech.ERROR)
            }
        }

    /** Chooses an explicit installed override, safe local default, or sole engine. */
    fun preferredEnginePackage(
        engines: List<TtsEngineInfo>,
        defaultPackage: String?,
        selectedOverride: String?,
    ): String? {
        if (engines.isEmpty()) return null
        if (selectedOverride != null) {
            selectedOverride.takeIf { selected -> engines.any { it.packageName == selected } }?.let { return it }
        }
        val defaultInfo = engines.firstOrNull { it.packageName == defaultPackage }
        return when {
            defaultInfo?.trust == EngineTrust.Local -> defaultPackage
            engines.size == 1 -> engines.single().packageName
            else -> null
        }
    }

    /** Represents a failed initialization without exposing a partially initialized handle. */
    private fun unusableResolution(status: Int): TtsResolutionResult =
        TtsResolutionResult(
            status = status,
            engines = emptyList(),
            defaultEnginePackage = null,
            handle = null,
        )

    /**
     * Verifies the connected engine and packages its current-locale offline voice catalog. [bindableBefore] holds the
     * engines Android could bind just before the playback connection was created.
     */
    private fun buildResolution(
        tts: TextToSpeech,
        status: Int,
        requestedEnginePackage: String?,
        bindableBefore: Set<String>?,
    ): TtsResolutionResult {
        val defaultEnginePackage = engineCatalog.defaultEnginePackage(tts)
        val rawEngines = engineCatalog.installedEngines(tts)
        val engines = rawEngines.toTtsEngineInfos()
        val verifiedPackage = engineCatalog.connectedEnginePackage(tts, requestedEnginePackage)
        val activePackage = verifiedPackage ?: requestedEnginePackage ?: defaultEnginePackage
        val locale = deviceLocale()
        val voiceResolution =
            activePackage
                ?.takeIf { active -> engines.any { it.packageName == active } }
                ?.let { active -> configureResolvedEngine(tts, locale, active, selectedVoice(active)) }
        if (activePackage == null || voiceResolution == null) {
            tts.shutdown()
            return TtsResolutionResult(
                status = status,
                engines = engines,
                defaultEnginePackage = defaultEnginePackage,
                handle = null,
            )
        }
        // Without a verified package, the playback connection reached activePackage only if Android could bind no
        // other engine, from just before it connected until now. Otherwise no second connection may vouch for it.
        val playbackIdentified =
            verifiedPackage != null ||
                listOf(bindableBefore, runCatching(bindableEngines).getOrNull()).all {
                    reachesOnly(it, activePackage, requestedEnginePackage)
                }
        // If every possible fallback is local, the connection is local even without its package identity.
        val trust =
            verifiedPackage?.let(::classify)
                ?: if (engines.all { it.trust == EngineTrust.Local }) EngineTrust.Local else EngineTrust.Unknown
        return TtsResolutionResult(
            status = status,
            engines = engines,
            defaultEnginePackage = defaultEnginePackage,
            languageWithoutVoice = locale.takeIf { lacksVoiceOnFreshConnection(tts, it) },
            handle =
                TtsEngineHandle(
                    textToSpeech = tts,
                    enginePackage = activePackage,
                    trust = trust,
                    voiceResolution = voiceResolution,
                    connectedPackageVerified = verifiedPackage != null,
                    openVoiceCatalogue =
                        if (playbackIdentified) {
                            {
                                ConnectedTtsVoiceCatalogue(
                                    context = appContext.applicationContext,
                                    factory = ttsFactory,
                                    enginePackage = activePackage,
                                    fallbackEngines = bindableEngines,
                                )
                            }
                        } else {
                            null
                        },
                ),
        )
    }

    /** The device's first configured language, which discovery resolves voices for. */
    private fun deviceLocale(): Locale {
        val configuredLocales = appContext.resources.configuration.locales
        return if (configuredLocales.isEmpty) Locale.getDefault() else configuredLocales[0]
    }

    /**
     * Asks the engine whether it supports [locale] at all. Android answers the same way when the call itself fails,
     * which is why a start that gets this answer retires its connection; asked here, on a connection that has only
     * just bound, the answer describes the engine. A thrown call records nothing.
     */
    private fun lacksVoiceOnFreshConnection(
        tts: TextToSpeech,
        locale: Locale,
    ): Boolean = runCatching { tts.isLanguageAvailable(locale) }.getOrNull() == TextToSpeech.LANG_NOT_SUPPORTED

    /** Applies a valid saved voice or the deterministic installed offline fallback for [locale]. */
    private fun configureResolvedEngine(
        tts: TextToSpeech,
        locale: Locale,
        enginePackage: String,
        requestedVoice: TtsVoiceKey?,
    ): TtsVoiceResolution? {
        if (tts.setAudioAttributes(speechAudioAttributes) != TextToSpeech.SUCCESS) return null
        return tts.voices?.let { voices ->
            applyResolvedVoice(enginePackage, locale, voices, requestedVoice, tts::setVoice) { tts.voice }
        }
    }

    /** Normalizes framework engine metadata into a stable, label-sorted catalog. */
    private fun List<TextToSpeech.EngineInfo>.toTtsEngineInfos(): List<TtsEngineInfo> =
        map { info ->
            val label = info.label.ifBlank { info.name }
            TtsEngineInfo(
                packageName = info.name,
                label = label,
                trust = classify(info.name),
            )
        }.sortedBy { it.label.lowercase() }

    private object DefaultTtsFactory : TtsFactory {
        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech = TextToSpeech(context, listener, engine)
    }

    internal companion object {
        val LOCAL_ENGINE_PACKAGES =
            setOf(
                "app.grapheneos.speechservices",
                "com.github.olga_yakovleva.rhvoice.android",
                "com.reecedunn.espeak",
            )

        /** Orders installed offline candidates deterministically for an utterance locale. */
        internal fun offlineVoiceCandidates(
            locale: Locale,
            voices: Collection<Voice>,
        ): List<Voice> =
            voices
                .filter { it.isOfflineFor(locale) }
                .sortedWith(
                    compareByDescending<Voice> { it.quality }
                        .thenBy { it.name }
                        .thenBy { it.locale.toLanguageTag() },
                )

        /** Resolves only an exact, unique, installed offline key for this engine and language. */
        internal fun resolveVoiceSelection(
            enginePackage: String,
            locale: Locale,
            voices: Collection<Voice>,
            requestedKey: TtsVoiceKey?,
        ): TtsVoiceResolution {
            val sameLanguage = voices.filter { it.locale.matchesLanguage(locale) }
            val keyCounts = sameLanguage.groupingBy { it.toVoiceKey(enginePackage) }.eachCount()
            val options =
                sameLanguage
                    .map { voice ->
                        val key = voice.toVoiceKey(enginePackage)
                        val unavailableReason =
                            when {
                                voice.name.isBlank() -> TtsVoiceUnavailableReason.InvalidIdentity
                                voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) ->
                                    TtsVoiceUnavailableReason.NotInstalled
                                voice.isNetworkConnectionRequired -> TtsVoiceUnavailableReason.RequiresNetwork
                                keyCounts[key] != 1 -> TtsVoiceUnavailableReason.Ambiguous
                                else -> null
                            }
                        TtsVoiceOption(
                            key,
                            voice.name.ifBlank { voice.locale.toLanguageTag() },
                            voice.locale.toLanguageTag(),
                            unavailableReason,
                        )
                    }.sortedWith(compareBy<TtsVoiceOption> { it.localeTag }.thenBy { it.label })
            val preferred =
                requestedKey
                    ?.takeIf { it.enginePackage == enginePackage }
                    ?.takeIf { exact -> keyCounts[exact] == 1 }
                    ?.let { exact ->
                        sameLanguage.singleOrNull { voice ->
                            voice.toVoiceKey(enginePackage) == exact && voice.isOfflineFor(locale)
                        }
                    }
            return TtsVoiceResolution(
                localeTag = locale.toLanguageTag(),
                options = options,
                requestedKey = requestedKey,
                effectiveKey = null,
                preferredVoice = preferred,
            )
        }

        /** Resolves, applies, and reports one deterministic installed offline voice. */
        internal fun applyResolvedVoice(
            enginePackage: String,
            locale: Locale,
            voices: Collection<Voice>,
            requestedKey: TtsVoiceKey?,
            setVoice: (Voice) -> Int,
            currentVoice: () -> Voice?,
        ): TtsVoiceResolution {
            val resolution = resolveVoiceSelection(enginePackage, locale, voices, requestedKey)
            val preferred = resolution.preferredVoice
            val appliedVoice =
                preferred?.takeIf { setVoice(it) == TextToSpeech.SUCCESS }
                    ?: offlineVoiceCandidates(locale, voices)
                        .asSequence()
                        .filterNot { it == preferred }
                        .firstOrNull { setVoice(it) == TextToSpeech.SUCCESS }
            val effective =
                (appliedVoice ?: currentVoice()?.takeIf { it.isOfflineFor(locale) })
                    ?.toVoiceKey(enginePackage)
            return resolution.copy(effectiveKey = effective)
        }

        /** Converts framework identity into the exact persisted three-part key. */
        private fun Voice.toVoiceKey(enginePackage: String) = TtsVoiceKey(enginePackage, name, locale.toLanguageTag())

        /** Enforces language, installation, and network invariants together. */
        private fun Voice.isOfflineFor(target: Locale): Boolean = locale.matchesLanguage(target) && isInstalledOffline()

        const val TTS_INIT_TIMEOUT_MS = 30_000L
    }
}

/** Rejects network voices and voices Android is still downloading before any text is submitted. */
internal fun Voice.isInstalledOffline(): Boolean =
    name.isNotBlank() &&
        !isNetworkConnectionRequired &&
        !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)

/** Matches equivalent ISO-639-1 and ISO-639-2 language codes without trusting malformed locale data. */
private fun Locale.matchesLanguage(other: Locale): Boolean =
    when {
        language.isBlank() || other.language.isBlank() -> false
        language.equals(other.language, ignoreCase = true) -> true
        else -> {
            val iso3Language = runCatching { getISO3Language() }.getOrNull()
            val otherIso3Language = runCatching { other.getISO3Language() }.getOrNull()
            !iso3Language.isNullOrBlank() &&
                !otherIso3Language.isNullOrBlank() &&
                iso3Language.equals(otherIso3Language, ignoreCase = true)
        }
    }
