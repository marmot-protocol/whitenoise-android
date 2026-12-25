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
        get() =
            engines.isNotEmpty() &&
                engines.firstOrNull { it.packageName == defaultPackage }?.trust != EngineTrust.Local
}

data class TtsEngineHandle(
    val textToSpeech: TextToSpeech,
    val enginePackage: String,
    val trust: EngineTrust,
    val voiceResolution: TtsVoiceResolution = TtsVoiceResolution.Empty,
    val connectedPackageVerified: Boolean = false,
    private val openVoiceCatalogue: (() -> ConnectedTtsVoiceCatalogue)? = null,
    private val shutdownOn: Executor = playbackShutdownExecutor,
    internal val providerRouteIsCurrent: () -> Boolean = { true },
    internal val reportedVoiceCatalogue: Boolean = false,
) {
    internal val connectionHealth = TtsConnectionHealth()
    private val catalogue =
        lazy {
            openVoiceCatalogue?.invoke()?.also { opened ->
                connectionHealth.observeCatalogueAbandoned { opened.hasAbandonedOpen }
            }
        }

    /** True when discovery saw an offline voice, same-language options, or any non-empty catalogue. */
    internal fun requiresOfflineVoice(): Boolean =
        voiceResolution.effectiveKey != null ||
            voiceResolution.options.isNotEmpty() ||
            reportedVoiceCatalogue

    /**
     * A second connection to this engine for per-sentence voice checks, opened on first use. Null when the playback
     * connection's engine is not known, so the checks read the playback connection itself.
     */
    val voiceCatalogue: TtsVoiceCatalogue? get() = catalogue.value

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
    val selectable: Boolean get() = unavailableReason == null
}

/** Current catalog, saved choice, and actual effective offline voice. */
data class TtsVoiceResolution(
    val localeTag: String,
    val options: List<TtsVoiceOption>,
    val requestedKey: TtsVoiceKey?,
    val effectiveKey: TtsVoiceKey?,
    internal val preferredVoice: Voice? = null,
) {
    val isUsingRequestedVoice: Boolean get() = requestedKey != null && requestedKey == effectiveKey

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
     * The device language for which [handle]'s voice catalogue, read as it connected, lists no voice at all, or null.
     * Android's language change looks its default voice up in that catalogue, so it would refuse that language and the
     * start would retire the connection; read-aloud refuses it up front instead. Only the device language is checked,
     * so other languages keep the ordinary start.
     */
    val languageWithoutVoice: Locale? = null,
    /** The device language [handle]'s voice catalogue was checked for, or null when no engine was checked. */
    val checkedLanguage: Locale? = null,
) {
    val hasUsableEngine: Boolean get() = status == TextToSpeech.SUCCESS && engines.isNotEmpty()

    /** True when [handle] is attached and its engine has no voice for [locale]'s language. */
    fun lacksVoiceFor(locale: Locale): Boolean = handle != null && languageWithoutVoice?.matchesLanguage(locale) == true

    /** Projects the resolved catalog into the settings screen's engine choice. */
    fun engineChoice(): TtsEngineChoice = TtsEngineChoice(defaultEnginePackage, engines)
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
    private val bindableEngines: (() -> Set<String>)? = null,
) {
    private val effectiveBindableEngines: () -> Set<String> =
        bindableEngines ?: { androidBindableEnginePackages(appContext) }
    private val speechAudioAttributes: AudioAttributes =
        AudioAttributes
            .Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

    private val resolutionMutex = Mutex()

    /**
     * Initializes one engine and returns its package information and offline voices.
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
                        val providerRoute = TtsProviderRoute(appContext, bindableEngines, enginePackage)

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
                                        buildResolution(tts, status, enginePackage, providerRoute)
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

    /**
     * Connects to [enginePackage] without starting any other engine, or returns null when it is not installed. When
     * it is installed but cannot be used, the result still lists every engine, so the user can choose another one.
     *
     * If Android itself cannot bind [enginePackage], it may connect its default or first-ranked system engine and
     * report success. Its public API can neither turn that off nor name the engine it reached, so such a connection
     * goes by [enginePackage] with [TtsEngineHandle.connectedPackageVerified] false. A reported substitute is refused.
     */
    suspend fun resolveInstalled(enginePackage: String): TtsResolutionResult? {
        val installed = runCatching { androidTtsEngineChoice(appContext) }.getOrNull()
        if (installed == null || installed.engines.none { it.packageName == enginePackage }) return null
        val connected = resolve(enginePackage)
        if (connected.handle?.enginePackage == enginePackage) return connected
        connected.handle?.release()
        return TtsResolutionResult(TextToSpeech.SUCCESS, installed.engines, installed.defaultPackage, handle = null)
    }

    /** Lists the installed engines without starting one, or returns null when Android reports none. */
    internal fun installedWithoutConnection(): TtsResolutionResult? =
        runCatching { androidTtsEngineChoice(appContext) }
            .getOrNull()
            ?.takeIf { it.engines.isNotEmpty() }
            ?.let { TtsResolutionResult(TextToSpeech.SUCCESS, it.engines, it.defaultPackage, handle = null) }

    /** Chooses an installed override, Android's installed default, or the sole engine. */
    fun preferredEnginePackage(
        engines: List<TtsEngineInfo>,
        defaultPackage: String?,
        selectedOverride: String?,
    ): String? =
        listOfNotNull(selectedOverride, defaultPackage).firstOrNull { candidate ->
            engines.any { it.packageName == candidate }
        } ?: engines.singleOrNull()?.packageName

    /** Represents a failed initialization without exposing a partially initialized handle. */
    private fun unusableResolution(status: Int): TtsResolutionResult =
        TtsResolutionResult(
            status = status,
            engines = emptyList(),
            defaultEnginePackage = null,
            handle = null,
        )

    /**
     * Resolves the engine and packages its current-locale offline voice catalog. [providerRoute] records which
     * engines Android could bind just before the playback connection was created.
     */
    private fun buildResolution(
        tts: TextToSpeech,
        status: Int,
        requestedEnginePackage: String?,
        providerRoute: TtsProviderRoute,
    ): TtsResolutionResult {
        val defaultEnginePackage = engineCatalog.defaultEnginePackage(tts)
        val rawEngines = engineCatalog.installedEngines(tts)
        val engines = rawEngines.toTtsEngineInfos()
        val verifiedPackage = engineCatalog.connectedEnginePackage(tts, requestedEnginePackage)
        val activePackage = verifiedPackage ?: requestedEnginePackage ?: defaultEnginePackage
        // Every read-aloud start reads in this language, so discovery checks the one a start will set.
        val locale = Locale.getDefault()
        val configured =
            activePackage
                ?.takeIf { active -> engines.any { it.packageName == active } }
                ?.let { active -> configureResolvedEngine(tts, locale, active, selectedVoice(active)) }
        val voiceResolution = configured?.first
        val reportedCatalogue = configured?.second == true
        if (activePackage == null || voiceResolution == null) {
            tts.shutdown()
            return TtsResolutionResult(status, engines, defaultEnginePackage, handle = null)
        }
        // Without a verified package, the playback connection reached activePackage only if Android could bind no
        // other engine, from just before it connected until now. Otherwise no second connection may vouch for it.
        val playbackIdentified =
            verifiedPackage != null ||
                listOf(providerRoute.bindableBefore, runCatching(effectiveBindableEngines).getOrNull()).all {
                    reachesOnly(it, activePackage, requestedEnginePackage)
                }
        val captureRoute = providerRoute.takeIf { bindableEngines == null }
        val catalogueOpener =
            if (playbackIdentified) {
                voiceCatalogueOpener(appContext, ttsFactory, activePackage, effectiveBindableEngines, captureRoute)
            } else {
                null
            }
        return TtsResolutionResult(
            status = status,
            engines = engines,
            defaultEnginePackage = defaultEnginePackage,
            // Read from a catalogue Android returned, not from a failure value that a silent rebind can also produce.
            languageWithoutVoice = locale.takeIf { voiceResolution.options.isEmpty() },
            checkedLanguage = locale,
            handle =
                TtsEngineHandle(
                    textToSpeech = tts,
                    enginePackage = activePackage,
                    trust = EngineTrust.Unknown,
                    voiceResolution = voiceResolution,
                    connectedPackageVerified = verifiedPackage != null,
                    providerRouteIsCurrent = providerRoute::isCurrent,
                    openVoiceCatalogue = catalogueOpener,
                    reportedVoiceCatalogue = reportedCatalogue,
                ),
        )
    }

    /** Applies a valid saved voice or the deterministic installed offline fallback for [locale]. */
    private fun configureResolvedEngine(
        tts: TextToSpeech,
        locale: Locale,
        enginePackage: String,
        requestedVoice: TtsVoiceKey?,
    ): Pair<TtsVoiceResolution, Boolean>? {
        if (tts.setAudioAttributes(speechAudioAttributes) != TextToSpeech.SUCCESS) return null
        return tts.voices?.let { voices ->
            applyResolvedVoice(enginePackage, locale, voices, requestedVoice, tts::setVoice) { tts.voice } to
                voices.isNotEmpty()
        }
    }

    /** Normalizes framework engine metadata into a stable, label-sorted catalog. */
    private fun List<TextToSpeech.EngineInfo>.toTtsEngineInfos(): List<TtsEngineInfo> =
        map { TtsEngineInfo(it.name, it.label.ifBlank { it.name }, EngineTrust.Unknown) }
            .sortedBy { it.label.lowercase() }

    private object DefaultTtsFactory : TtsFactory {
        override fun create(
            context: Context,
            listener: TextToSpeech.OnInitListener,
            engine: String?,
        ): TextToSpeech = TextToSpeech(context, listener, engine)
    }

    internal companion object {
        /** Orders unambiguous installed offline candidates deterministically for an utterance locale. */
        internal fun offlineVoiceCandidates(
            locale: Locale,
            voices: Collection<Voice>,
        ): List<Voice> {
            val sameLanguage = voices.filter { it.locale.matchesLanguage(locale) }
            val identityCounts = sameLanguage.groupingBy { it.name to it.locale.toLanguageTag() }.eachCount()
            return sameLanguage
                .filter { it.isInstalledOffline() && identityCounts[it.name to it.locale.toLanguageTag()] == 1 }
                .sortedWith(
                    compareByDescending<Voice> { it.quality }
                        .thenBy { it.name }
                        .thenBy { it.locale.toLanguageTag() },
                )
        }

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
                (
                    appliedVoice
                        ?: currentVoice()?.takeIf { it.isOfflineFor(locale) && voices.confirmsUniqueOffline(it) }
                )?.toVoiceKey(enginePackage)
            return resolution.copy(effectiveKey = effective)
        }

        /** Converts framework identity into the exact persisted three-part key. */
        private fun Voice.toVoiceKey(enginePackage: String) = TtsVoiceKey(enginePackage, name, locale.toLanguageTag())

        /** Enforces language, installation, and network invariants together. */
        private fun Voice.isOfflineFor(target: Locale): Boolean = locale.matchesLanguage(target) && isInstalledOffline()

        const val TTS_INIT_TIMEOUT_MS = 30_000L
    }
}

/** Returns a lazy opener for the secondary voice-catalogue connection, wiring single-pass capture when set. */
private fun voiceCatalogueOpener(
    appContext: Context,
    factory: TtsFactory,
    enginePackage: String,
    fallbackEngines: () -> Set<String>,
    captureRoute: TtsProviderRoute?,
): () -> ConnectedTtsVoiceCatalogue =
    {
        ConnectedTtsVoiceCatalogue(
            context = appContext.applicationContext,
            factory = factory,
            enginePackage = enginePackage,
            fallbackEngines = fallbackEngines,
        ).apply {
            if (captureRoute != null) {
                captureServices = { captureAndroidTtsServices(appContext, ownerRoute = captureRoute) }
            }
        }
    }

/** Rejects network voices and voices Android is still downloading before any text is submitted. */
internal fun Voice.isInstalledOffline(): Boolean =
    name.isNotBlank() &&
        !isNetworkConnectionRequired &&
        !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)

/** Returns the sole matching voice for [key] when its identity is unique in this catalogue and installed offline. */
internal fun Collection<Voice>.uniqueInstalledOfflineWithKey(key: TtsVoiceKey?): Voice? =
    key?.let { filter { it.matchesVoiceKey(key) }.singleOrNull()?.takeIf(Voice::isInstalledOffline) }

/** True when this catalogue has exactly one voice matching [applied]'s identity and it is installed offline. */
internal fun Collection<Voice>.confirmsUniqueOffline(applied: Voice?): Boolean =
    applied?.let { filter { it.matchesVoiceIdentity(applied) }.singleOrNull()?.isInstalledOffline() } == true

/** True when [other] shares this voice's name and BCP-47 locale tag. */
internal fun Voice.matchesVoiceIdentity(other: Voice): Boolean =
    name == other.name &&
        locale.toLanguageTag() == other.locale.toLanguageTag()

/** True when this voice matches the saved three-part [key]'s voice name and locale tag. */
internal fun Voice.matchesVoiceKey(key: TtsVoiceKey): Boolean =
    name == key.voiceName &&
        locale.toLanguageTag() == key.localeTag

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
