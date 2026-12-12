package dev.ipf.whitenoise.android.audio.tts

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Thin adapter that keeps Android framework calls out of the queue state machine.
 *
 * [speak] returns at once and hands the sentence to the service on [handOff]'s thread, in call order. Each sentence's
 * installed-offline-voice check runs there, just before the sentence leaves the app, so the binder catalogue read never
 * blocks the caller. A refused sentence is reported through the queue's error callback.
 *
 * Android runs one call at a time per [TextToSpeech] instance, so the check reads [voiceCatalogue], a second connection
 * to the same engine, rather than [textToSpeech]. A slow lookup then never holds up [stop] or [setLanguage] on the
 * playback connection. Without a catalogue, or when the catalogue cannot prove it reached the playback engine, the
 * check reads the playback connection.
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
) : TtsSpeechEngine {
    private val retired = AtomicBoolean()
    private val detached = AtomicBoolean()

    @Volatile
    private var enforceOfflineVoice = requireOfflineVoice

    /** The rate the controller set for the next sentence, applied when that sentence is handed off. */
    @Volatile
    private var speechRate: Float? = null

    /** Hand-off-thread-only cache of the last rate accepted by [textToSpeech] and its voice version. */
    private var lastAppliedRate: Float? = null
    private var lastAppliedRateVoiceVersion: Long = -1L

    private val handOffs = TtsSerialHandOff(handOff)

    /** What the playback connection may still be saying, so a stop knows whether it has to reach the engine. */
    private val playback = PlaybackActivity()

    /** The installed offline voice the last language change applied, which each sentence's check looks for. */
    @Volatile
    private var appliedVoice: Voice? = null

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
                // isCurrent() is scoped to the preflight lifetime and expires as soon as prepareLanguage()
                // returns its ticket. Guard deferred warm-up on handle lifetime (retirement/detachment);
                // ConnectedTtsVoiceCatalogue.warmUp() enforces catalogue release and sole-bindable-engine checks.
                if (canWarmCatalogue()) voiceCatalogue?.warmUp()
            }
        }
        return status
    }

    private fun canWarmCatalogue(): Boolean = enforceOfflineVoice && !retired.get() && !detached.get()

    /** Runs one language change, serialized with others; see [setLanguage] and [setLanguageWhenSilent]. */
    private fun changeLanguage(
        locale: Locale,
        waitForSilence: Boolean,
        isCurrent: () -> Boolean,
    ): Int =
        languageChanges.withLock {
            if (retired.get()) return@withLock TextToSpeech.LANG_NOT_SUPPORTED
            handOffs.beginVoiceChange { voiceChanges.incrementAndGet() }
            var change: LanguageChange? = null
            try {
                // No sentence starts from here, so playback falls silent. A stop silences it at once and wakes this.
                if (waitForSilence) playback.awaitSilent(isCurrent)
                if (isCurrent()) {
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
        val enforce = requireOfflineVoice || requested != null || voices.isNotEmpty()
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
        // A language without an installed offline voice is refused, and recorded as refused, so no sentence passes
        // its check on either lookup until a later language change applies a voice.
        if (enforce && resolution.effectiveKey == null) {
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
            voice = voices.withKey(resolution.effectiveKey),
            enforceOfflineVoice = enforce,
        )
    }

    /** Records an accepted language change for the sentences checked after it. Runs under the gate. */
    private fun publish(change: LanguageChange) {
        if (!change.applied) return
        languageRefused = change.refused
        appliedVoice = change.voice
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
                    playback.finished(id)
                    onDone(id)
                },
                { id, error ->
                    playback.finished(id)
                    if (error == TextToSpeech.ERROR_SERVICE || error == TextToSpeech.ERROR) retire(error)
                    onError(id, error)
                },
                onRangeStart,
                { id, interrupted ->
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
        handOffs.onRefused = null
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
        if (retired.get()) return TextToSpeech.ERROR
        val rate = speechRate
        handOffs.submit(utteranceId) { current ->
            var outcome: Int? = RECHECK_VOICE
            while (outcome == RECHECK_VOICE) {
                // Read together once no language change is under way, so a check never sees one half applied. A stop
                // during that wait drops the sentence.
                val (checkedVoice, voice) =
                    handOffs.whenVoiceSettled(current) { voiceChanges.get() to appliedVoice } ?: return@submit null
                // Apply speech rate outside the gate so a stop never waits for it, skipping redundant
                // framework setSpeechRate calls when the engine already holds this rate for the settled voice.
                applySpeechRateIfNeeded(rate, checkedVoice)
                // The lookup runs outside the gate, so a stop or a language change never waits for it. Null means the
                // queue was stopped while the check waited for the playback connection to fall silent.
                val voiceCheck = voiceAllowed(voice, current)
                val allowed = voiceCheck.allowed
                val providerChanged =
                    current() &&
                        withPostReadServicesSnapshot(voiceCheck.postReadServices) { !providerRouteIsCurrent() }
                outcome =
                    handOffs.exclusive {
                        when {
                            // A stopped queue's sentence never leaves the app.
                            allowed == null || !current() -> null
                            checkedVoice != voiceChanges.get() -> RECHECK_VOICE
                            retired.get() -> TextToSpeech.ERROR
                            providerChanged -> retire(TextToSpeech.ERROR)
                            !allowed -> TextToSpeech.ERROR
                            else -> {
                                playback.started(utteranceId)
                                val status = textToSpeech.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
                                if (status == TextToSpeech.SUCCESS) {
                                    status
                                } else {
                                    playback.finished(utteranceId)
                                    retire(status)
                                }
                            }
                        }
                    }
            }
            outcome
        }
        return TextToSpeech.SUCCESS
    }

    /** Applies [rate] on the hand-off thread only when the rate or settled voice version changed. */
    private fun applySpeechRateIfNeeded(
        rate: Float?,
        checkedVoice: Long,
    ) {
        if (rate == null) return
        if (lastAppliedRate == rate && lastAppliedRateVoiceVersion == checkedVoice) return
        val rateStatus = textToSpeech.setSpeechRate(rate)
        if (rateStatus == TextToSpeech.SUCCESS && voiceChanges.get() == checkedVoice && !retired.get()) {
            lastAppliedRate = rate
            lastAppliedRateVoiceVersion = checkedVoice
        } else {
            lastAppliedRate = null
        }
    }

    /** Checks the language's voice policy, waiting for silence if the playback connection must be read. */
    private fun voiceAllowed(
        voice: Voice?,
        current: () -> Boolean,
    ): VoiceCheckResult =
        when {
            languageRefused -> VoiceCheckResult(false)
            enforceOfflineVoice || selectedVoice() != null ->
                stillListsOffline(
                    applied = voice,
                    awaitPlaybackSilent = { playback.awaitSilent(current) },
                    playbackVoice = { connectionHealth.voiceRead.measure(::currentFrameworkVoice) },
                    readCatalogue = { connectionHealth.voiceRead.measure { voiceCatalogue?.read() } },
                )
            else -> VoiceCheckResult(true)
        }

    /**
     * Drops sentences not yet handed off, including one whose check is in flight, then stops framework synthesis at
     * once. It waits only for a speak call in flight, never for a voice lookup, so audio stops when the queue reports
     * it stopped. A voice read on the playback connection happens only while it is silent, and then the stop leaves
     * that connection alone instead of waiting behind the read.
     */
    override fun stop() {
        handOffs.stop {
            // Playback stays marked audible until the framework stop returns, so a language change waiting for silence
            // cannot take the connection first while speech still plays.
            // Retirement forbids new speech, not stopping speech the connection already accepted.
            if (playback.mayBeAudible() && textToSpeech.stop() != TextToSpeech.SUCCESS) retire(TextToSpeech.ERROR)
            playback.clear()
        }
    }
}

/** Marks a sentence whose voice changed during its check, so it checks again against the new voice. */
private const val RECHECK_VOICE = Int.MIN_VALUE

/** The catalogue voice [key] names, if any. */
private fun Collection<Voice>.withKey(key: TtsVoiceKey?): Voice? =
    key?.let { firstOrNull { it.name == key.voiceName && it.locale.toLanguageTag() == key.localeTag } }

/** Outcome of one per-sentence voice check plus any fresh post-read services snapshot to reuse immediately. */
private class VoiceCheckResult(
    val allowed: Boolean?,
    val postReadServices: TtsServicesSnapshot? = null,
)

/**
 * Whether the playback engine still lists [applied] as an installed offline voice. This catalogue answers when it can
 * only have reached the playback engine. Otherwise [playbackVoice], the playback connection's own voice, answers once
 * [awaitPlaybackSilent] reports that connection silent, so no earlier sentence is audible while the read holds it. Null
 * when the queue was stopped during that wait.
 */
private fun stillListsOffline(
    applied: Voice?,
    awaitPlaybackSilent: () -> Boolean,
    playbackVoice: () -> Voice?,
    readCatalogue: () -> TtsVoiceRead?,
): VoiceCheckResult =
    when (val read = readCatalogue() ?: TtsVoiceRead.EngineUnverified) {
        is TtsVoiceRead.Listed -> VoiceCheckResult(read.voices.confirms(applied), read.postReadServices)
        TtsVoiceRead.EngineUnverified ->
            VoiceCheckResult(if (awaitPlaybackSilent()) playbackVoice()?.isInstalledOffline() == true else null)
        TtsVoiceRead.Unreadable -> VoiceCheckResult(false)
    }

/** Whether this catalogue still lists [applied] as an installed offline voice. */
private fun Collection<Voice>.confirms(applied: Voice?): Boolean =
    applied != null && any { it.name == applied.name && it.locale == applied.locale && it.isInstalledOffline() }

/**
 * A worker of one engine's own that hands its sentences to the speech service in order, off the main thread, so a voice
 * lookup stuck on a replaced engine never holds up the next one. Its thread ends once idle.
 */
private fun newHandOffWorker(): Executor =
    ThreadPoolExecutor(0, 1, HAND_OFF_IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "tts-hand-off").apply { isDaemon = true }
    }

/** How long an idle hand-off worker keeps its thread. */
private const val HAND_OFF_IDLE_SECONDS = 30L

/**
 * The utterances the playback connection accepted and has not yet finished, failed or stopped. They are known only
 * while the queue's listener reports their ends; until then any of them may be audible.
 */
private class PlaybackActivity {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /** Guarded by [lock]. */
    private val active = mutableSetOf<String>()

    /** Guarded by [lock]. Whether a listener reports each utterance's end. */
    private var tracking = false

    /** Starts or stops tracking with the queue's listener. Without it, no utterance can be known to have ended. */
    fun track(listening: Boolean) =
        lock.withLock {
            tracking = listening
            active.clear()
            changed.signalAll()
        }

    /** Records an utterance about to be handed to the playback connection. */
    fun started(utteranceId: String) =
        lock.withLock {
            if (tracking) active += utteranceId
        }

    /** Records that the playback connection finished, failed or stopped [utteranceId]. */
    fun finished(utteranceId: String?) =
        lock.withLock {
            if (active.remove(utteranceId)) changed.signalAll()
        }

    /** Whether an accepted utterance may still be audible. Without a listener reporting their ends, any may be. */
    fun mayBeAudible(): Boolean = lock.withLock { !tracking || active.isNotEmpty() }

    /**
     * Waits until no accepted utterance is audible, or until [current] reports its queue stopped. True when the
     * connection is silent and the queue still current.
     */
    fun awaitSilent(current: () -> Boolean): Boolean =
        lock.withLock {
            while (active.isNotEmpty() && current()) changed.await()
            current()
        }

    /** Forgets every utterance once a stop has silenced them, and wakes waiting checks and language changes. */
    fun clear() =
        lock.withLock {
            active.clear()
            changed.signalAll()
        }
}

/**
 * What one language change did on the playback connection. [applied] is false when Android kept its current language
 * and voice, and then nothing else is recorded. [refused] marks a language without an installed offline voice.
 */
private class LanguageChange(
    val status: Int,
    val applied: Boolean = false,
    val locale: Locale? = null,
    val voice: Voice? = null,
    val enforceOfflineVoice: Boolean? = null,
    val refused: Boolean = false,
)

internal fun androidTtsProgressListener(
    onStart: (String?) -> Unit,
    onDone: (String?) -> Unit,
    onError: (String?, Int) -> Unit,
    onRangeStart: (String?, Int, Int, Int) -> Unit,
    onStop: (String?, Boolean) -> Unit,
): UtteranceProgressListener =
    object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            onStart(utteranceId)
        }

        override fun onDone(utteranceId: String?) {
            onDone(utteranceId)
        }

        override fun onStop(
            utteranceId: String?,
            interrupted: Boolean,
        ) {
            onStop(utteranceId, interrupted)
        }

        override fun onRangeStart(
            utteranceId: String?,
            start: Int,
            end: Int,
            frame: Int,
        ) {
            onRangeStart(utteranceId, start, end, frame)
        }

        @Deprecated("Framework fallback without a detailed error code")
        override fun onError(utteranceId: String?) {
            onError(utteranceId, TextToSpeech.ERROR)
        }

        override fun onError(
            utteranceId: String?,
            errorCode: Int,
        ) {
            onError(utteranceId, errorCode)
        }
    }
