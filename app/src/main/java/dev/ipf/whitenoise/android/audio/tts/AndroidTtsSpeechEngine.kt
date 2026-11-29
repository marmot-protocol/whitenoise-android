package dev.ipf.whitenoise.android.audio.tts

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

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
internal class AndroidTtsSpeechEngine(
    private val textToSpeech: TextToSpeech,
    private val enginePackage: String = "",
    private val selectedVoice: () -> TtsVoiceKey? = { null },
    private val onVoiceResolved: (TtsVoiceResolution) -> Unit = {},
    private val requireOfflineVoice: Boolean = false,
    private val onConnectionUncertain: () -> Unit = {},
    private val voiceCatalogue: TtsVoiceCatalogue? = null,
    handOff: Executor = newHandOffWorker(),
) : TtsSpeechEngine {
    private val retired = AtomicBoolean()

    @Volatile
    private var enforceOfflineVoice = requireOfflineVoice

    /** The rate the controller set for the next sentence, applied when that sentence is handed off. */
    @Volatile
    private var speechRate: Float? = null

    private val handOffs = SerialHandOff(handOff)

    /** The installed offline voice the last language change applied, which each sentence's check looks for. */
    @Volatile
    private var appliedVoice: Voice? = null

    /** Advanced by each language change, so a sentence checked before one checks again. */
    private val voiceChanges = AtomicLong()

    override var effectiveLocale: Locale? = null
        private set

    /**
     * Applies voice policy without reusing a framework object which may have silently reconnected. A language Android
     * rejects leaves its current voice, and the voice each queued sentence is checked against, unchanged.
     */
    @Suppress("ReturnCount")
    override fun setLanguage(locale: Locale): Int =
        handOffs.exclusive {
            // Exclusive with hand-offs, so a sentence is never checked under one voice and spoken under the next.
            if (retired.get()) return@exclusive TextToSpeech.LANG_NOT_SUPPORTED
            val status = textToSpeech.setLanguage(locale)
            if (status == TextToSpeech.LANG_NOT_SUPPORTED) return@exclusive retire(status)
            // Android keeps its current voice when it rejects a language, so the queued sentences keep theirs too.
            if (status < TextToSpeech.LANG_AVAILABLE) return@exclusive status
            voiceChanges.incrementAndGet()
            appliedVoice = null
            effectiveLocale = locale
            if (enginePackage.isEmpty()) return@exclusive status
            val voices = textToSpeech.voices ?: return@exclusive retire(TextToSpeech.LANG_NOT_SUPPORTED)
            val requested = selectedVoice()
            enforceOfflineVoice = requireOfflineVoice || requested != null || voices.isNotEmpty()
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
            effectiveLocale = resolution.effectiveKey?.localeTag?.let(Locale::forLanguageTag) ?: locale
            appliedVoice = voices.withKey(resolution.effectiveKey)
            onVoiceResolved(resolution)
            if (retired.get() || (enforceOfflineVoice && resolution.effectiveKey == null)) {
                TextToSpeech.LANG_NOT_SUPPORTED
            } else {
                status
            }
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
        handOffs.onRefused = onError
        textToSpeech.setOnUtteranceProgressListener(
            androidTtsProgressListener(
                onStart,
                onDone,
                { id, error ->
                    if (error == TextToSpeech.ERROR_SERVICE || error == TextToSpeech.ERROR) retire(error)
                    onError(id, error)
                },
                onRangeStart,
                onStop,
            ),
        )
    }

    /** Detaches the queue listener before an engine is replaced or released. */
    override fun clearCallbacks() {
        handOffs.onRefused = null
        textToSpeech.setOnUtteranceProgressListener(null)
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
            // The rate comes first, so the cancellation check below is the last step before the text leaves the app.
            rate?.let(textToSpeech::setSpeechRate)
            var outcome: Int? = RECHECK_VOICE
            while (outcome == RECHECK_VOICE) {
                // Read together under the gate, so a check never sees a language change half applied.
                val (checkedVoice, voice) = handOffs.exclusive { voiceChanges.get() to appliedVoice }
                // The lookup runs outside the gate, so a stop or a language change never waits for it.
                val allowed =
                    !(enforceOfflineVoice || selectedVoice() != null) ||
                        voiceCatalogue.stillListsOffline(voice, ::currentFrameworkVoice)
                outcome =
                    handOffs.exclusive {
                        when {
                            // A stopped queue's sentence never leaves the app.
                            !current() -> null
                            checkedVoice != voiceChanges.get() -> RECHECK_VOICE
                            retired.get() || !allowed -> TextToSpeech.ERROR
                            else -> {
                                val status = textToSpeech.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
                                if (status == TextToSpeech.SUCCESS) status else retire(status)
                            }
                        }
                    }
            }
            outcome
        }
        return TextToSpeech.SUCCESS
    }

    /**
     * Drops sentences not yet handed off, then stops framework synthesis at once. It waits only for a speak call in
     * flight, never for a voice lookup, so audio stops when the queue reports it stopped.
     */
    override fun stop() {
        handOffs.stop {
            if (!retired.get() && textToSpeech.stop() != TextToSpeech.SUCCESS) retire(TextToSpeech.ERROR)
        }
    }
}

/** Marks a sentence whose voice changed during its check, so it checks again against the new voice. */
private const val RECHECK_VOICE = Int.MIN_VALUE

/** The catalogue voice [key] names, if any. */
private fun Collection<Voice>.withKey(key: TtsVoiceKey?): Voice? =
    key?.let { firstOrNull { it.name == key.voiceName && it.locale.toLanguageTag() == key.localeTag } }

/**
 * Whether the playback engine still lists [applied] as an installed offline voice. This catalogue answers when it can
 * only have reached the playback engine. Otherwise [playbackVoice], the playback connection's own voice, answers, and a
 * stop or language change can then wait for that read.
 */
private fun TtsVoiceCatalogue?.stillListsOffline(
    applied: Voice?,
    playbackVoice: () -> Voice?,
): Boolean =
    when (val read = this?.read() ?: TtsVoiceRead.EngineUnverified) {
        is TtsVoiceRead.Listed -> read.voices.confirms(applied)
        TtsVoiceRead.EngineUnverified -> playbackVoice()?.isInstalledOffline() == true
        TtsVoiceRead.Unreadable -> false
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
 * Runs hand-offs in submission order on [executor]. [stop] drops every hand-off not yet handed over, and a refused
 * hand-off drops the rest of its queue, reporting only the refused sentence to [onRefused]. [gate] is held for a
 * hand-off's final queue check and speak call, for a stop and for a voice change, never for a voice lookup.
 */
private class SerialHandOff(
    private val executor: Executor,
) {
    private val gate = Any()
    private val queue = AtomicLong()

    /** Written only on [executor]'s thread. */
    @Volatile
    private var refusedQueue = -1L

    @Volatile
    var onRefused: ((String?, Int) -> Unit)? = null

    /**
     * Queues [handOff] behind earlier submissions; it is skipped if its queue was stopped or refused first. [handOff]
     * gets a check that its queue is still current, to repeat just before it speaks, and returns null to drop quietly.
     */
    fun submit(
        utteranceId: String,
        handOff: (current: () -> Boolean) -> Int?,
    ) {
        val submittedIn = queue.get()
        val current = { submittedIn == queue.get() }
        executor.execute {
            if (!current() || submittedIn == refusedQueue) return@execute
            val status = handOff(current) ?: return@execute
            if (status != TextToSpeech.SUCCESS) {
                refusedQueue = submittedIn
                // Reported outside the gate: the callback takes the controller's lock.
                onRefused?.invoke(utteranceId, status)
            }
        }
    }

    /** Drops every hand-off not yet handed over, then runs [halt] once no speak call is in flight. */
    fun stop(halt: () -> Unit) {
        queue.incrementAndGet()
        synchronized(gate, halt)
    }

    /** Runs [block] while no hand-off is between its final queue check and its speak call. */
    fun <T> exclusive(block: () -> T): T = synchronized(gate, block)
}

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
