package dev.ipf.whitenoise.android.audio.tts

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thin adapter that keeps Android framework calls out of the queue state machine.
 *
 * [speak] returns at once and hands the sentence to the service on [handOff]'s thread, in call order. The
 * installed-offline-voice check runs there, before the sentence leaves the app, so the binder catalogue read never
 * blocks the caller. A refused sentence is reported through the queue's error callback.
 *
 * Android runs one call at a time per [TextToSpeech] instance, so the check reads [voiceCatalogue], a second connection
 * to the same engine, rather than [textToSpeech]. A slow lookup then never holds up [stop] or [setLanguage] on the
 * playback connection. Each sentence is then checked on its own.
 *
 * Without a catalogue, or when the catalogue cannot prove it reached the playback engine, the check reads the playback
 * connection, which has to wait until nothing is audible. One such check also covers the sentences already waiting, up
 * to the queue's look-ahead, so the engine can prepare the next sentence while one plays, see [PlaybackVoiceCheck].
 */
@Suppress("TooManyFunctions")
internal class AndroidTtsSpeechEngine(
    private val textToSpeech: TextToSpeech,
    private val enginePackage: String = "",
    private val selectedVoice: () -> TtsVoiceKey? = { null },
    private val onVoiceResolved: (TtsVoiceResolution) -> Unit = {},
    private val requireOfflineVoice: Boolean = false,
    private val onConnectionUncertain: () -> Unit = {},
    private val voiceCatalogue: TtsVoiceCatalogue? = null,
    private val handOff: Executor = newHandOffWorker(),
    private val connectionHealth: TtsConnectionHealth = TtsConnectionHealth(),
    private val providerRouteIsCurrent: () -> Boolean = { true },
    private val initialVoiceKey: TtsVoiceKey? = null,
) : TtsSpeechEngine {
    private val retired = AtomicBoolean()
    private val quarantined = AtomicBoolean()
    private val detached = AtomicBoolean()

    override val isQuarantined: Boolean get() = quarantined.get()
    override val reportsAsyncAcceptance: Boolean = true

    @Volatile
    override var onUtteranceAccepted: ((String) -> Unit)? = null

    @Volatile
    private var enforceOfflineVoice = requireOfflineVoice

    /** The rate the controller set for the next sentence, applied when that sentence is handed off. */
    @Volatile
    private var speechRate: Float? = null

    /** Hand-off-thread-only cache of the last rate accepted by [textToSpeech] and its voice version. */
    private var lastAppliedRate: Float? = null
    private var lastAppliedRateVoiceVersion: Long = -1L
    private val confirmedUtteranceRates = ConcurrentHashMap<String, Float>()

    override val reportsConfirmedSpeechRate: Boolean = true

    override fun confirmedSpeechRateFor(utteranceId: String): Float? = confirmedUtteranceRates[utteranceId]

    private val handOffs = TtsSerialHandOff(handOff)

    /** Numbers sentences in submission order, so a playback check knows which ones were already waiting for it. */
    private val submissions = AtomicLong()

    /** Hand-off-thread-only: the last passed check that read the playback connection. */
    private var playbackCheck: PlaybackVoiceCheck? = null

    init {
        (voiceCatalogue as? ConnectedTtsVoiceCatalogue)?.let { connected ->
            connectionHealth.observeCatalogueAbandoned { connected.hasAbandonedOpen }
        }
    }

    /** What the playback connection may still be saying, so a stop knows whether it has to reach the engine. */
    private val playback = PlaybackActivity()

    internal fun setAwaitSilentHookForTesting(onAwaitEntered: (() -> Unit)?) {
        playback.onAwaitEntered = onAwaitEntered
    }

    /** The installed offline voice the last language change applied, which each sentence's check looks for. */
    @Volatile
    private var appliedVoice: Voice? = null

    @Volatile
    private var appliedVoiceKey: TtsVoiceKey? = initialVoiceKey

    /** Set by a refused language change and cleared by an accepted one; no sentence passes its check meanwhile. */
    @Volatile
    private var languageRefused = false

    /** Advanced at the start and end of each language change, so a sentence checked before one checks again. */
    private val voiceChanges = AtomicLong()

    /** Serializes language changes with each other. A stop and a hand-off's final step never wait for it. */
    private val languageChanges = ReentrantLock()
    private val preparedLanguageChanges = Mutex()

    override var effectiveLocale: Locale? = null
        private set

    /**
     * Applies voice policy without reusing a framework object which may have silently reconnected. A language Android
     * rejects leaves its current voice, and the voice each queued sentence is checked against, unchanged.
     *
     * The framework calls wait on the playback connection, which a voice check may be reading, so they run outside the
     * gate: a stop never waits for them. Hand-offs hold their final step from the start of the change until it is
     * published, so a sentence is never checked under one voice and spoken under the next.
     */
    override fun setLanguage(locale: Locale): Int = changeLanguage(locale, waitForSilence = false) { true }

    /**
     * [setLanguage] for a new start, applied only once nothing is audible: Android's language change reads the voice
     * list while holding the playback connection, and a stop needs that connection to silence speech. A request that
     * [isCurrent] no longer allows, after a stop or a newer start, never reaches the engine.
     */
    override fun setLanguageWhenSilent(
        locale: Locale,
        isCurrent: () -> Boolean,
    ): Int = changeLanguage(locale, waitForSilence = true, isCurrent)

    /** Waits for the preceding start without taking a thread, applies on I/O, then pre-warms the catalogue. */
    override suspend fun prepareLanguage(
        locale: Locale,
        isCurrent: () -> Boolean,
    ): Int {
        val status =
            preparedLanguageChanges.withLock {
                withContext(Dispatchers.IO) { setLanguageWhenSilent(locale, isCurrent) }
            }
        if (status >= TextToSpeech.LANG_AVAILABLE && canWarmCatalogue() && isCurrent()) {
            handOff.execute {
                // Guard deferred warm-up on handle lifetime and track it under connectionHealth so a wedged warm-up
                // marks the connection stalled rather than silently stranding the first utterance.
                if (canWarmCatalogue()) connectionHealth.voiceRead.measure { voiceCatalogue?.warmUp() }
            }
        }
        return status
    }

    private fun canWarmCatalogue(): Boolean {
        val active = !retired.get() && !quarantined.get() && !detached.get()
        return enforceOfflineVoice && active
    }

    /** Runs one language change, serialized with others; see [setLanguage] and [setLanguageWhenSilent]. */
    private fun changeLanguage(
        locale: Locale,
        waitForSilence: Boolean,
        isCurrent: () -> Boolean,
    ): Int =
        languageChanges.withLock {
            if (retired.get() || quarantined.get()) return@withLock TextToSpeech.LANG_NOT_SUPPORTED
            handOffs.beginVoiceChange { voiceChanges.incrementAndGet() }
            var change: LanguageChange? = null
            try {
                // No sentence starts from here, so playback falls silent. A stop silences it at once and wakes this.
                if (waitForSilence) playback.awaitSilent(isCurrent)
                if (isCurrent() && !quarantined.get()) {
                    val applied = connectionHealth.languageChange.measure { applyLanguage(locale) }
                    change = applied
                    applied.status
                } else {
                    TextToSpeech.ERROR
                }
            } finally {
                handOffs.endVoiceChange {
                    change?.let(::publish)
                    voiceChanges.incrementAndGet()
                }
            }
        }

    /** Applies [locale] and its voice on the playback connection, outside the gate, and reports what changed. */
    @Suppress("ReturnCount")
    private fun applyLanguage(locale: Locale): LanguageChange {
        val status = textToSpeech.setLanguage(locale)
        if (status == TextToSpeech.LANG_NOT_SUPPORTED) return LanguageChange(retire(status))
        // Android keeps its current voice when it rejects a language, so the queued sentences keep theirs too.
        if (status < TextToSpeech.LANG_AVAILABLE) return LanguageChange(status)
        if (enginePackage.isEmpty()) return LanguageChange(status, applied = true, locale = locale)
        val voices =
            textToSpeech.voices
                ?: return LanguageChange(retire(TextToSpeech.LANG_NOT_SUPPORTED), applied = true, locale = locale)
        val requested = selectedVoice()
        val alreadyEnforced = enforceOfflineVoice || requireOfflineVoice
        val enforce = alreadyEnforced || requested != null || voices.isNotEmpty()
        val resolution =
            if (voices.isEmpty()) {
                TtsEngineResolver.resolveVoiceSelection(enginePackage, locale, voices, requested)
            } else {
                TtsEngineResolver.applyResolvedVoice(
                    enginePackage = enginePackage,
                    locale = locale,
                    voices = voices,
                    requestedKey = requested,
                    setVoice = ::selectFrameworkVoice,
                    currentVoice = ::currentFrameworkVoice,
                )
            }
        onVoiceResolved(resolution)
        if (retired.get()) return LanguageChange(TextToSpeech.LANG_NOT_SUPPORTED)
        val reconstructedVoice = voices.uniqueInstalledOfflineWithKey(resolution.effectiveKey)
        if (enforce && (resolution.effectiveKey == null || reconstructedVoice == null)) {
            return LanguageChange(
                status = TextToSpeech.LANG_NOT_SUPPORTED,
                applied = true,
                locale = locale,
                enforceOfflineVoice = true,
                refused = true,
            )
        }
        return LanguageChange(
            status = status,
            applied = true,
            locale = resolution.effectiveKey?.localeTag?.let(Locale::forLanguageTag) ?: locale,
            voice = reconstructedVoice,
            voiceKey = resolution.effectiveKey,
            enforceOfflineVoice = enforce,
        )
    }

    /** Records an accepted language change for the sentences checked after it. Runs under the gate. */
    private fun publish(change: LanguageChange) {
        if (!change.applied) return
        languageRefused = change.refused
        appliedVoice = change.voice
        appliedVoiceKey = change.voiceKey
        effectiveLocale = change.locale
        change.enforceOfflineVoice?.let { enforceOfflineVoice = it }
    }

    /** Treats an ambiguous framework failure as the end of the consented connection. */
    private fun retire(status: Int): Int {
        if (retired.compareAndSet(false, true)) onConnectionUncertain()
        return status
    }

    /** The framework can return its normal error value after reconnecting behind the same object. */
    private fun selectFrameworkVoice(voice: Voice): Int {
        if (retired.get()) return TextToSpeech.ERROR
        val status = textToSpeech.setVoice(voice)
        return if (status == TextToSpeech.LANG_NOT_SUPPORTED) retire(status) else status
    }

    /** Null cannot distinguish an unavailable voice from framework IPC failure. */
    private fun currentFrameworkVoice(): Voice? {
        if (retired.get()) return null
        return textToSpeech.voice ?: run {
            retire(TextToSpeech.ERROR)
            null
        }
    }

    /** Null cannot distinguish an unreadable voice set from framework IPC failure. */
    private fun currentFrameworkVoices(): Set<Voice>? {
        if (retired.get()) return null
        return textToSpeech.voices ?: run {
            retire(TextToSpeech.ERROR)
            null
        }
    }

    /** Records the controller's bounded speech rate for the sentences submitted after it. */
    override fun setSpeechRate(rate: Float) {
        speechRate = rate
    }

    /** Installs one listener that forwards every queue lifecycle callback. */
    override fun setCallbacks(
        onStart: (String?) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String?, Int) -> Unit,
        onRangeStart: (String?, Int, Int, Int) -> Unit,
        onStop: (String?, Boolean) -> Unit,
    ) {
        detached.set(false)
        handOffs.onRefused = onError
        textToSpeech.setOnUtteranceProgressListener(
            androidTtsProgressListener(
                onStart,
                { id ->
                    id?.let(confirmedUtteranceRates::remove)
                    playback.finished(id) { onDone(id) }
                },
                { id, error ->
                    id?.let(confirmedUtteranceRates::remove)
                    playback.finished(id)
                    if (error == TextToSpeech.ERROR_SERVICE || error == TextToSpeech.ERROR) retire(error)
                    onError(id, error)
                },
                onRangeStart,
                { id, interrupted ->
                    id?.let(confirmedUtteranceRates::remove)
                    playback.finished(id)
                    onStop(id, interrupted)
                },
            ),
        )
        playback.track(true)
    }

    /** Detaches the queue listener before an engine is replaced or released. */
    override fun clearCallbacks() {
        detached.set(true)
        onUtteranceAccepted = null
        handOffs.onRefused = null
        confirmedUtteranceRates.clear()
        textToSpeech.setOnUtteranceProgressListener(null)
        playback.track(false)
    }

    /** Enqueues ordinary speech without an explicit per-utterance volume. */
    override fun speak(
        text: String,
        utteranceId: String,
    ): Int = enqueue(text, utteranceId, null)

    /** Sends Android's per-utterance volume only for explicit media mixing. */
    override fun speak(
        text: String,
        utteranceId: String,
        volume: Float,
    ): Int =
        enqueue(
            text,
            utteranceId,
            Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0f, 1f))
            },
        )

    /**
     * Queues an utterance for hand-off. It reaches the service only if the installed-voice restriction still holds
     * when its turn comes; otherwise it and the rest of its queue are refused.
     */
    private fun enqueue(
        text: String,
        utteranceId: String,
        params: Bundle?,
    ): Int {
        if (retired.get() || quarantined.get()) return TextToSpeech.ERROR
        val sentence = PendingSentence(text, utteranceId, params, speechRate, submissions.incrementAndGet())
        handOffs.submit(utteranceId) { current ->
            val outcome = runVerifiedHandOff(sentence, current)
            if (outcome == TextToSpeech.SUCCESS && !quarantined.get() && !retired.get()) {
                onUtteranceAccepted?.invoke(utteranceId)
            }
            outcome
        }
        return TextToSpeech.SUCCESS
    }

    /** Checks the voice for [sentence], then hands it over unless its queue or voice changed meanwhile. */
    private fun runVerifiedHandOff(
        sentence: PendingSentence,
        current: () -> Boolean,
    ): Int? {
        var outcome: Int? = RECHECK_VOICE
        while (outcome == RECHECK_VOICE) {
            val (checkedVoice, voice) =
                handOffs.whenVoiceSettled(current) { voiceChanges.get() to appliedVoice } ?: return null
            val settledKey = appliedVoiceKey
            val confirmedRate = applySpeechRateIfNeeded(sentence.rate, checkedVoice)
            val voiceCheck = voiceCheckFor(sentence.submission, checkedVoice, voice, settledKey, current)
            val allowed = voiceCheck.allowed
            val catalogueAbandoned = (voiceCatalogue as? ConnectedTtsVoiceCatalogue)?.hasAbandonedOpen == true
            val providerChanged =
                current() &&
                    withPostReadServicesSnapshot(voiceCheck.postReadServices) { !providerRouteIsCurrent() }
            outcome =
                handOffs.exclusive {
                    when {
                        allowed == null || !current() -> null
                        checkedVoice != voiceChanges.get() -> RECHECK_VOICE
                        retired.get() || quarantined.get() -> TextToSpeech.ERROR
                        providerChanged -> retire(TextToSpeech.ERROR)
                        !allowed && catalogueAbandoned -> {
                            markQuarantined()
                            TextToSpeech.ERROR
                        }
                        !allowed -> TextToSpeech.ERROR
                        else -> submitVerifiedSpeak(sentence, confirmedRate)
                    }
                }
        }
        return outcome
    }

    /** Makes the framework speak call for a checked sentence, under the hand-off gate. */
    private fun submitVerifiedSpeak(
        sentence: PendingSentence,
        confirmedRate: Float?,
    ): Int {
        val utteranceId = sentence.utteranceId
        if (confirmedRate != null) {
            confirmedUtteranceRates[utteranceId] = confirmedRate
        } else {
            confirmedUtteranceRates.remove(utteranceId)
        }
        playback.started(utteranceId)
        val status = textToSpeech.speak(sentence.text, TextToSpeech.QUEUE_ADD, sentence.params, utteranceId)
        return if (status == TextToSpeech.SUCCESS) {
            status
        } else {
            confirmedUtteranceRates.remove(utteranceId)
            playback.finished(utteranceId)
            retire(status)
        }
    }

    /** Applies [rate] on the hand-off thread when changed and returns the confirmed rate or null if rejected. */
    private fun applySpeechRateIfNeeded(
        rate: Float?,
        checkedVoice: Long,
    ): Float? =
        when {
            rate == null -> lastAppliedRate.takeIf { lastAppliedRateVoiceVersion == checkedVoice }
            lastAppliedRate == rate && lastAppliedRateVoiceVersion == checkedVoice -> rate
            else -> {
                val rateStatus = textToSpeech.setSpeechRate(rate)
                if (rateStatus == TextToSpeech.SUCCESS && voiceChanges.get() == checkedVoice && !retired.get()) {
                    lastAppliedRate = rate
                    lastAppliedRateVoiceVersion = checkedVoice
                    rate
                } else {
                    lastAppliedRate = null
                    null
                }
            }
        }

    /**
     * The voice check for one sentence: the playback check made while it was already waiting, if that still stands, or
     * a new one.
     */
    private fun voiceCheckFor(
        submission: Long,
        checkedVoice: Long,
        voice: Voice?,
        voiceKey: TtsVoiceKey?,
        current: () -> Boolean,
    ): VoiceCheckResult {
        if (playbackCheck?.covers(submission, checkedVoice) == true) return VoiceCheckResult(true)
        val check = voiceAllowed(voice, voiceKey, current)
        val waiting = check.lastWaitingSubmission
        if (check.allowed == true && waiting != null) {
            val lookAhead = submission + TtsPlaybackQueue.TTS_ENQUEUE_LOOKAHEAD_CHUNKS - 1
            playbackCheck = PlaybackVoiceCheck(current, checkedVoice, minOf(waiting, lookAhead))
        }
        return check
    }

    /** Checks the language's voice policy, waiting for silence if the playback connection must be read. */
    private fun voiceAllowed(
        voice: Voice?,
        voiceKey: TtsVoiceKey?,
        current: () -> Boolean,
    ): VoiceCheckResult =
        when {
            languageRefused -> VoiceCheckResult(false)
            enforceOfflineVoice || selectedVoice() != null ->
                stillListsOffline(
                    applied = voice,
                    appliedKey = voiceKey,
                    checks =
                        OfflineVoiceChecks(
                            current = current,
                            awaitPlaybackSilent = { playback.awaitSilent(current, afterReports = true) },
                            playbackVoice = { connectionHealth.voiceRead.measure(::currentFrameworkVoice) },
                            playbackVoices = { connectionHealth.voiceRead.measure(::currentFrameworkVoices) },
                            readCatalogue = { connectionHealth.voiceRead.measure { voiceCatalogue?.read() } },
                            lastSubmission = submissions::get,
                        ),
                )
            else -> VoiceCheckResult(true)
        }

    /** Drops pending hand-offs, silences active framework synthesis, and avoids wedging on blocked gate or stop IPC. */
    override fun stop() {
        if (quarantined.get()) {
            quarantineNow()
            return
        }
        var stopTimedOut = false
        val stopped =
            handOffs.tryStop(STOP_GATE_TIMEOUT_MS) {
                if (playback.mayBeAudible()) {
                    when (runBoundedFrameworkStop(STOP_IPC_TIMEOUT_MS, textToSpeech::stop)) {
                        null -> {
                            stopTimedOut = true
                            quarantined.set(true)
                        }
                        TextToSpeech.SUCCESS -> Unit
                        else -> retire(TextToSpeech.ERROR)
                    }
                }
                confirmedUtteranceRates.clear()
                playback.clear()
            }
        when {
            !stopped -> onPlaybackStalled()
            stopTimedOut -> quarantineNow()
        }
    }

    /** Marks the adapter quarantined without dropping the current hand-off's refusal callback. */
    private fun markQuarantined() {
        connectionHealth.markPlaybackStalled()
        quarantined.set(true)
        confirmedUtteranceRates.clear()
        playback.clear()
    }

    /**
     * Marks the adapter quarantined and invalidates queued submissions without blocking on [handOffs] or binder IPC.
     */
    internal fun quarantineNow() {
        // The queue goes first, so a check that the quarantine wakes finds it stopped instead of waiting on.
        handOffs.quarantine()
        markQuarantined()
    }

    override fun onPlaybackStalled() {
        quarantineNow()
        Thread({ runCatching { textToSpeech.stop() } }, "tts-stall-stop").apply {
            isDaemon = true
            start()
        }
    }

    private companion object {
        const val STOP_GATE_TIMEOUT_MS = 50L
        const val STOP_IPC_TIMEOUT_MS = 400L
    }
}
