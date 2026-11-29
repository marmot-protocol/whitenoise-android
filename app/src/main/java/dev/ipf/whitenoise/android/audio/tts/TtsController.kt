package dev.ipf.whitenoise.android.audio.tts

import android.os.SystemClock
import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.audio.NoisyAudioRouteRegistrar
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekResolver
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSeekTarget
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.Locale

internal interface TtsSpeechEngine {
    val effectiveLocale: Locale? get() = null

    fun setLanguage(locale: Locale): Int

    fun setSpeechRate(rate: Float)

    fun setCallbacks(
        onStart: (String?) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String?, Int) -> Unit,
        onRangeStart: (String?, Int, Int, Int) -> Unit,
        onStop: (String?, Boolean) -> Unit,
    )

    fun clearCallbacks()

    fun speak(
        text: String,
        utteranceId: String,
    ): Int

    /** Submits an utterance with a bounded per-utterance volume override. */
    fun speak(
        text: String,
        utteranceId: String,
        volume: Float,
    ): Int = speak(text, utteranceId)

    fun stop()
}

internal interface TtsAudioFocus {
    fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean

    /** Requests focus appropriate for ordinary playback or explicit media mixing. */
    fun acquire(
        mode: TtsAudioFocusMode,
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean = acquire(onFocusLoss, onOwnerSurrender)

    fun release()
}

/** Audio-focus policy for the current read-aloud session. */
internal enum class TtsAudioFocusMode {
    Full,
    MediaMix,
}

/** User-relevant reason the most recent start request did not begin. */
internal enum class TtsStartFailure {
    None,
    AudioFocusDenied,
    EngineUnavailable,
    UnsupportedLanguage,
    EmptyContent,
}

/**
 * Process-wide read-aloud controller. Engine lifecycle and trust selection stay
 * with the engine resolver; this class owns text chunking and playback state.
 *
 * Word-level position comes only from usable engine range callbacks. When an
 * engine omits timing, the queue keeps its sentence-level passage: elapsed time
 * cannot establish which word is audible during engine startup or starvation.
 * Queue preparation, history navigation, persistence, and pace tracking live in
 * smaller collaborators; methods share the engine/session lock owned here.
 */
@Suppress("LargeClass", "LongParameterList", "TooManyFunctions")
class TtsController internal constructor(
    audioFocus: TtsAudioFocus,
    private val maxChunkLength: Int = TextToSpeech.getMaxSpeechInputLength(),
    // Re-read per utterance so a rate change lands at the next sentence
    // boundary — quieter than re-queueing the current sentence.
    private val speechRate: () -> Float = { 1.0f },
    private val mediaMixEnabled: () -> Boolean = { false },
    private val mediaMixVolume: () -> Float = { 1.0f },
    private val isMediaPlaybackActive: () -> Boolean = { true },
    private val timingStore: TtsTimingStore? = null,
    private val preparationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    noisyRoutes: NoisyAudioRouteRegistrar = NoisyAudioRouteRegistrar.None,
) {
    private companion object {
        const val MIN_SPEECH_VOLUME = 0f
        const val MAX_SPEECH_VOLUME = 1f
    }

    // Every focus request and release below goes through this wrapper, so the
    // headphone-disconnect listener lives exactly as long as the focus hold.
    private val audioFocus = TtsNoisyRouteFocus(audioFocus, noisyRoutes, ::pauseForNoisyRoute)

    /** Advanced by each headphone disconnect or audio focus loss; a seek loading across one cannot resume speech. */
    private val playbackSilences =
        dev.ipf.whitenoise.android.state
            .StalenessGuard()

    /** Silence generation when the pending target seek was deferred. */
    private var targetSeekRoute = playbackSilences.capture()

    /** True while the headphone-disconnect listener is registered. */
    internal val listensForNoisyRoute: Boolean get() = audioFocus.listening

    private val preparation = TtsQueuePreparation(maxChunkLength)

    private var engine: TtsSpeechEngine? = null
    private var engineKey: String = ""
    private val rangeProbe = TtsRangeCapabilityProbe()
    private val pace = TtsPaceTracker(timingStore, { engineKey }, clock)
    private val utteranceRates = mutableMapOf<String, Float>()
    private var activeTiming: ActiveUtteranceTiming? = null

    private var activeFocusMode = TtsAudioFocusMode.Full

    internal var lastStartFailure: TtsStartFailure = TtsStartFailure.None
        private set

    // Locale of the active queue, retained so history pages loaded mid-session
    // chunk with the same sentence iterator the session started with.
    private var queueLocale: Locale = Locale.getDefault()

    // A usable range proves only the voice selected for this locale. Keep the
    // attachment-wide verdict provisional again when setLanguage can select a
    // different voice without replacing the engine instance.
    private var capabilityLocale: Locale? = null
    private var rangeVerdictKey: String = ""
    private val queue =
        TtsPlaybackQueue(
            stopEngine = {
                utteranceRates.clear()
                activeTiming = null
                // Whatever is submitted next belongs to a new engine queue, so
                // no gap may span this point. The opener is deliberately LEFT
                // in place rather than discarded: refusing it by the epoch it
                // carries is what makes the refusal reason say what actually
                // happened, and a trace that reports every pause, skip and rate
                // change as "there was no opener" is worth less than one that
                // names the queue replacement. engineHasSpoken and
                // bootstrapRetired survive too: the voice does not go cold
                // again because a session ended, and re-colding it here would
                // refuse the only gap a two-sentence message produces.
                pace.onQueueReplaced()
                engine?.stop()
            },
            enqueue = { chunk, utteranceId ->
                engine?.let {
                    val appliedRate = speechRate()
                    it.setSpeechRate(appliedRate)
                    utteranceRates[utteranceId] = appliedRate
                    val result =
                        if (activeFocusMode == TtsAudioFocusMode.MediaMix) {
                            it.speak(
                                chunk.text,
                                utteranceId,
                                mediaMixVolume().coerceIn(MIN_SPEECH_VOLUME, MAX_SPEECH_VOLUME),
                            )
                        } else {
                            it.speak(chunk.text, utteranceId)
                        }
                    if (result != TextToSpeech.SUCCESS) {
                        utteranceRates.remove(utteranceId)
                    }
                    result
                } ?: TextToSpeech.ERROR
            },
            onTerminal = ::releaseTerminalAudioFocus,
            onInterrupted = audioFocus::release,
        )

    /** Approximate seconds until the active message finishes at the current voice pace and rate. */
    @Synchronized
    fun estimatedMessageRemainingSeconds(): Int? =
        queue.estimatedMessageRemainingSeconds(
            pace.msPerUnitAt1x,
            audibleSpeechRate(),
        )

    /**
     * The rate the audible utterance actually started at. A rate change only re-queues pending
     * chunks at the next boundary, so the sentence being spoken keeps the rate it was enqueued
     * with — reading the requested rate here would shorten the estimate before playback speeds
     * up. With nothing audible, after a pause or a re-queue, the requested rate is the one the
     * next chunk will use.
     */
    private fun audibleSpeechRate(): Float = activeTiming?.rate ?: speechRate()

    private val preparationRequests =
        dev.ipf.whitenoise.android.state
            .StalenessGuard()

    /**
     * The latest prepared start still applying its language, guarded by this lock. Only it may commit, and a stop or
     * a silence cancels it and gives back its audio focus.
     */
    private var pendingPreflight: LanguagePreflight? = null

    val state: StateFlow<TtsState> = queue.state

    @Synchronized
    internal fun attachEngine(
        engine: TtsSpeechEngine,
        engineKey: String = "",
    ) {
        if (this.engine === engine) return
        if (this.engine != null) {
            stopForEngineReplacement()
            this.engine?.clearCallbacks()
        }
        this.engine = engine
        // A different engine is a different capability and a different voice:
        // seed both from what this engine taught in earlier sessions, never
        // from whatever the previous engine left behind.
        this.engineKey = engineKey
        rangeProbe.restore(null)
        capabilityLocale = null
        rangeVerdictKey = ""
        pace.resetCalibration()
        utteranceRates.clear()
        activeTiming = null
        pace.resetMeasurements()
        engine.setCallbacks(::onStart, ::onDone, ::onError, ::onRangeStart, ::onStop)
    }

    @Synchronized
    internal fun detachEngine() {
        if (engine == null) return
        stopForEngineReplacement()
        engine?.clearCallbacks()
        engine = null
        engineKey = ""
        rangeProbe.restore(null)
        capabilityLocale = null
        rangeVerdictKey = ""
        utteranceRates.clear()
        activeTiming = null
        pace.resetMeasurements()
    }

    /** Starts a queue only after engine, focus, and language gates succeed. */
    @Synchronized
    fun speak(
        text: String,
        locale: Locale,
    ): Boolean = speak(listOf(TtsSpeakableEntry(senderKey = "", senderDisplayName = "", text = text)), locale)

    /** Starts projected messages without disturbing an old queue when a preflight gate refuses. */
    @Synchronized
    fun speak(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
    ): Boolean {
        preparationRequests.advance()
        return speakPrepared(entries, locale, startSentenceIndex)
    }

    /**
     * Starts [entries] once focus and language gates pass. A prepared start passes [preparedMessages] with
     * [preparedLanguageStatus], the answer its language preflight already got off this lock, so the commit never
     * calls the engine's language change again on the caller's thread.
     */
    private fun speakPrepared(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int,
        preparedMessages: List<TtsQueuedMessage>? = null,
        preparedLanguageStatus: Int? = null,
    ): Boolean {
        lastStartFailure = TtsStartFailure.None
        val activeEngine = engine
        val messages =
            if (activeEngine == null) {
                lastStartFailure = TtsStartFailure.EngineUnavailable
                null
            } else {
                prepareFocus(entries)?.let { focus ->
                    prepareStartMessages(activeEngine, entries, locale, preparedMessages, preparedLanguageStatus, focus)
                        ?.let { it to focus }
                }
            } ?: return false
        return startPreparedQueue(messages.first, messages.second, locale, startSentenceIndex)
    }

    private fun startPreparedQueue(
        messages: List<TtsQueuedMessage>,
        focus: TtsStartFocus,
        locale: Locale,
        startSentenceIndex: Int,
    ): Boolean {
        if (capabilityLocale != locale) {
            rangeVerdictKey = restoreTtsRangeCapability(rangeProbe, timingStore, engineKey, locale)
        }
        capabilityLocale = locale
        activeFocusMode = focus.requestedMode
        queue.start(messages, startSentenceIndex = startSentenceIndex.coerceAtLeast(0))
        return state.value !is TtsState.Error
    }

    private fun prepareFocus(entries: List<TtsSpeakableEntry>): TtsStartFocus? {
        if (boundedSpeakableEntries(entries).isEmpty()) {
            lastStartFailure = TtsStartFailure.EmptyContent
            return null
        }
        val requestedFocusMode = requestedFocusMode()
        val previousFocusMode = activeFocusMode
        val hadSpeakingQueue = state.value is TtsState.Speaking
        return when {
            !acquireAudioFocus(requestedFocusMode) -> {
                lastStartFailure = TtsStartFailure.AudioFocusDenied
                restorePreviousFocusIfNeeded(hadSpeakingQueue, previousFocusMode)
                null
            }
            else -> TtsStartFocus(requestedFocusMode, previousFocusMode, hadSpeakingQueue)
        }
    }

    /**
     * Applies [locale], unless [preparedLanguageStatus] already holds the answer to that, and builds the queue's
     * messages for the language the engine actually uses.
     */
    private fun prepareStartMessages(
        activeEngine: TtsSpeechEngine,
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        preparedMessages: List<TtsQueuedMessage>?,
        preparedLanguageStatus: Int?,
        focus: TtsStartFocus,
    ): List<TtsQueuedMessage>? {
        val languageStatus = preparedLanguageStatus ?: activeEngine.setLanguage(locale)
        val effectiveLocale = activeEngine.effectiveLocale ?: locale
        if (preparedMessages != null && effectiveLocale != locale) {
            audioFocus.release()
            restorePreviousFocusIfNeeded(focus.wasSpeaking, focus.previousMode)
            lastStartFailure = TtsStartFailure.UnsupportedLanguage
            return null
        }
        val messages = preparedMessages ?: with(preparation) { entries.toQueuedMessages(effectiveLocale) }
        return validateStartMessages(messages, effectiveLocale, languageStatus, focus)
    }

    private fun validateStartMessages(
        messages: List<TtsQueuedMessage>,
        effectiveLocale: Locale,
        languageStatus: Int,
        focus: TtsStartFocus,
    ): List<TtsQueuedMessage>? {
        if (messages.isEmpty()) {
            lastStartFailure = TtsStartFailure.EmptyContent
            audioFocus.release()
            restorePreviousFocusIfNeeded(focus.wasSpeaking, focus.previousMode)
            return null
        }
        queueLocale = effectiveLocale
        return if (languageStatus < TextToSpeech.LANG_AVAILABLE) {
            lastStartFailure = TtsStartFailure.UnsupportedLanguage
            val chunkCount = messages.sumOf { it.chunks.size }
            queue.failBeforePlayback(
                TtsError.Synthesis,
                chunkCount = chunkCount,
                messageCount = messages.size,
                messagePreview = messages.first().preview,
            )
            null
        } else {
            messages
        }
    }

    /**
     * Text work runs outside the controller lock; only its current owner can commit.
     * [isCurrent] runs under that monitor and must remain a quick, nonblocking ownership predicate,
     * without IO or application locks ordered against this controller.
     */
    internal suspend fun speakAsync(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int = 0,
        startRenderedHit: PreparedRenderedHit? = null,
        isCurrent: () -> Boolean = { true },
        onPreparing: () -> Boolean,
    ): Boolean {
        val preflight =
            synchronized(this) {
                if (isCurrent()) {
                    lastStartFailure = TtsStartFailure.None
                    claimLanguagePreflight(entries)
                } else {
                    null
                }
            }
        val ticket = preflight?.let { preparationTicket(it, locale, isCurrent) } ?: return false
        try {
            return if (!onPreparing()) {
                false
            } else {
                completePreparation(ticket, entries, startSentenceIndex, startRenderedHit, isCurrent)
            }
        } finally {
            synchronized(this) {
                if (preparationRequests.isCurrent(ticket.generation) && state.value is TtsState.Preparing) stop()
            }
        }
    }

    /**
     * Resolves a prepared hit off-lock, then revalidates caller, ticket, engine and locale before commit.
     * An explicit rendered hit cannot fall back to a guessed sentence. If an authorized replacement fails
     * mapping, the caller may report a generic start refusal; the old queue is not resumed implicitly.
     */
    private suspend fun completePreparation(
        ticket: PreparationTicket,
        entries: List<TtsSpeakableEntry>,
        startSentenceIndex: Int,
        startRenderedHit: PreparedRenderedHit?,
        isCurrent: () -> Boolean,
    ): Boolean {
        val preparedStart =
            withContext(preparationDispatcher) {
                val job = currentCoroutineContext()
                val messages =
                    with(preparation) {
                        entries.toQueuedMessages(ticket.locale) {
                            !job.isActive ||
                                !preparationRequests.isCurrent(ticket.generation)
                        }
                    }
                val resolvedStart =
                    startRenderedHit
                        ?.let { hit ->
                            messages.firstOrNull()?.prepared?.let { prepared ->
                                PreparedSeekResolver.resolve(prepared, hit)
                            }
                        }.let { target ->
                            if (startRenderedHit == null) {
                                startSentenceIndex
                            } else {
                                (target as? PreparedSeekTarget.Sentence)?.ordinal
                            }
                        }
                messages to resolvedStart
            }
        val (messages, resolvedStart) = preparedStart
        if (resolvedStart == null) return false
        return synchronized(this) {
            val currentOwner = isCurrent() && preparationRequests.isCurrent(ticket.generation)
            if (!currentOwner ||
                engine !== ticket.engine ||
                (ticket.engine.effectiveLocale ?: ticket.locale) != ticket.locale
            ) {
                return@synchronized false
            }
            // No other start or stop came since the preflight, so its language answer still stands.
            speakPrepared(entries, ticket.locale, resolvedStart, messages, ticket.languageStatus)
        }
    }

    private fun validatedEngine(entries: List<TtsSpeakableEntry>): TtsSpeechEngine? {
        val activeEngine = engine
        val failure =
            when {
                activeEngine == null -> TtsStartFailure.EngineUnavailable
                boundedSpeakableEntries(entries).isEmpty() -> TtsStartFailure.EmptyContent
                else -> null
            }
        if (failure != null) lastStartFailure = failure
        return if (failure == null) activeEngine else null
    }

    /**
     * Claims the engine and audio focus for a prepared start, under this lock and without calling the engine. The
     * claim holds only while it stays [pendingPreflight] and the preparation generation stands: a newer start, a stop
     * or a silence such as a headphone disconnect ends it.
     */
    private fun claimLanguagePreflight(entries: List<TtsSpeakableEntry>): LanguagePreflight? =
        validatedEngine(entries)?.let { activeEngine ->
            val focus = TtsStartFocus(requestedFocusMode(), activeFocusMode, state.value is TtsState.Speaking)
            if (acquireAudioFocus(focus.requestedMode)) {
                LanguagePreflight(activeEngine, focus, preparationRequests.capture()).also { pendingPreflight = it }
            } else {
                lastStartFailure = TtsStartFailure.AudioFocusDenied
                restorePreviousFocusIfNeeded(focus.wasSpeaking, focus.previousMode)
                null
            }
        }

    /**
     * Applies [locale] to the claimed engine on [preparationDispatcher], outside this lock, then turns the claim into
     * a ticket. A language change can wait on the engine's playback connection while a voice check reads it, so it
     * never runs on the caller's thread or while holding this lock, where a stop or the next state read would wait
     * too. A claim that a stop or another start superseded meanwhile yields no ticket.
     */
    private suspend fun preparationTicket(
        preflight: LanguagePreflight,
        locale: Locale,
        isCurrent: () -> Boolean,
    ): PreparationTicket? {
        val languageStatus =
            try {
                withContext(preparationDispatcher) { preflight.engine.setLanguage(locale) }
            } catch (cancelled: CancellationException) {
                synchronized(this) { abandonLanguagePreflight(preflight) }
                throw cancelled
            }
        return synchronized(this) {
            when {
                // A stop, a silence or a newer start took over meanwhile, and with it the audio focus.
                pendingPreflight !== preflight || !preparationRequests.isCurrent(preflight.generation) -> null
                !isCurrent() || engine !== preflight.engine -> {
                    abandonLanguagePreflight(preflight)
                    null
                }
                languageStatus < TextToSpeech.LANG_AVAILABLE -> {
                    lastStartFailure = TtsStartFailure.UnsupportedLanguage
                    abandonLanguagePreflight(preflight)
                    null
                }
                else -> {
                    pendingPreflight = null
                    val effective = preflight.engine.effectiveLocale ?: locale
                    val generation = preparationRequests.advance()
                    activeFocusMode = preflight.focus.requestedMode
                    queueLocale = effective
                    queue.beginTextPreparation()
                    PreparationTicket(generation, preflight.engine, effective, languageStatus)
                }
            }
        }
    }

    /**
     * Gives back a claim's audio focus, restoring an earlier queue's focus. A claim another start or stop superseded
     * leaves focus to its new owner.
     */
    private fun abandonLanguagePreflight(preflight: LanguagePreflight) {
        if (pendingPreflight !== preflight || !preparationRequests.isCurrent(preflight.generation)) return
        pendingPreflight = null
        audioFocus.release()
        restorePreviousFocusIfNeeded(preflight.focus.wasSpeaking, preflight.focus.previousMode)
    }

    /**
     * Cancels a prepared start still applying its language, so it can never commit, for example on the speaker after
     * headphones disconnect. Its audio focus goes back here unless a speaking or preparing queue gives it back next.
     */
    private fun cancelPendingPreflight() {
        if (pendingPreflight == null) return
        pendingPreflight = null
        if (state.value !is TtsState.Speaking && state.value !is TtsState.Preparing) audioFocus.release()
    }

    /** Appends more messages to an active read-aloud session (auto-read). */
    @Synchronized
    fun appendSpeech(
        entry: TtsSpeakableEntry,
        // Retained for callers; appends must use the active session's resolved locale.
        @Suppress("UnusedParameter") locale: Locale,
    ): Boolean {
        val message = with(preparation) { entry.toQueuedMessage(queueLocale) }
        return message != null && queue.append(listOf(message))
    }

    /**
     * Called when the global speech rate changes so an in-flight queue picks
     * the new rate up at the next sentence boundary (the engine pre-buffers
     * remaining utterances, so without this the change would never land).
     */
    @Synchronized
    fun onSpeechRateChanged() {
        queue.refreshPendingChunksAtNextBoundary()
    }

    /** Re-submits pending utterances at the next boundary without rebuilding the session window. */
    @Synchronized
    fun onMediaMixVolumeChanged() {
        if (activeFocusMode == TtsAudioFocusMode.MediaMix) {
            queue.refreshPendingChunksAtNextBoundary()
        }
    }

    @Synchronized
    fun pause() {
        if (state.value !is TtsState.Speaking) return
        queue.pause()
        audioFocus.release()
    }

    /** Returns the callback generation invalidated by later TTS playback actions. */
    @Synchronized
    internal fun playbackCallbackGeneration(): Long = queue.callbackGeneration

    /** Explicit transport changes invalidate a pending UI start; natural completion does not. */
    @Synchronized
    internal fun speechStartProjectionGuard(): () -> Boolean {
        val preparationGeneration = preparationRequests.capture()
        val callbackGeneration = queue.callbackGeneration
        val sessionId = state.value.sessionId
        return {
            synchronized(this) {
                val current = state.value
                preparationRequests.isCurrent(preparationGeneration) &&
                    (
                        queue.callbackGeneration == callbackGeneration ||
                            (current is TtsState.Idle && current.sessionId == sessionId)
                    )
            }
        }
    }

    /**
     * Headphones disconnected: nothing may continue on the speaker. Speech pauses at its sentence,
     * a session parked for a seek pauses too, and a first start still preparing is cancelled.
     */
    @Synchronized
    private fun pauseForNoisyRoute() = silencePlayback()

    /**
     * Audio focus was lost or surrendered: speech pauses, and a start still preparing must not speak
     * once it finishes. A first start is cancelled and a session parked for a seek pauses, so only an
     * explicit resume or start speaks again (#3708).
     */
    @Synchronized
    private fun pauseForFocusLoss() = silencePlayback()

    /**
     * Stops every state that could still produce speech without discarding a resumable session, and
     * keeps a seek that is still loading from resuming afterwards.
     */
    private fun silencePlayback() {
        playbackSilences.advance()
        cancelPendingPreflight()
        when (val current = state.value) {
            is TtsState.Speaking -> pause()
            is TtsState.Preparing ->
                if (current.retained is TtsState.Speaking) {
                    queue.pauseParked()
                    audioFocus.release()
                } else {
                    stop()
                }
            is TtsState.Paused, is TtsState.Error, is TtsState.Idle -> Unit
        }
    }

    @Synchronized
    fun resume() {
        if (state.value !is TtsState.Paused || !acquireAudioFocus()) return
        queue.resume()
    }

    @Synchronized
    fun stop() {
        cancelPendingPreflight()
        preparationRequests.advance()
        when (state.value) {
            is TtsState.Speaking, is TtsState.Preparing -> {
                queue.stop()
                audioFocus.release()
            }

            is TtsState.Paused,
            is TtsState.Error,
            -> queue.stop()

            is TtsState.Idle -> Unit
        }
    }

    @Synchronized
    fun skipNextMessage(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!canNavigate()) return TtsNavigationOutcome.Inactive
        return queue.skipNextMessage(deferAtEdge)
    }

    @Synchronized
    fun skipPreviousMessage(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!canNavigate()) return TtsNavigationOutcome.Inactive
        return queue.skipPreviousMessage(deferAtEdge)
    }

    @Synchronized
    fun skipNextSentence(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!canNavigate()) return TtsNavigationOutcome.Inactive
        return queue.skipNextSentence(deferAtEdge)
    }

    @Synchronized
    fun skipPreviousSentence(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!canNavigate()) return TtsNavigationOutcome.Inactive
        return queue.skipPreviousSentence(deferAtEdge)
    }

    /** Seeks within the current queue. A tap-to-jump resumes paused playback. */
    @Synchronized
    fun seekToSentence(
        messageIdHex: String,
        sentenceIndex: Int,
        expectedProjectionId: String? = null,
    ): TtsSeekResult {
        val queued = queue.queuedMessagesSnapshot().firstOrNull { it.messageIdHex == messageIdHex }
        if (queued != null &&
            expectedProjectionId != null &&
            queued.projectionId != expectedProjectionId
        ) {
            return TtsSeekResult.SentenceOutOfRange
        }
        return seekValidatedSentence(messageIdHex, sentenceIndex)
    }

    private fun seekValidatedSentence(
        messageIdHex: String,
        sentenceIndex: Int,
    ): TtsSeekResult {
        val wasPaused = state.value is TtsState.Paused
        // A tap-to-jump is a playback intent. Do not silently move the paused
        // cursor when another audio owner refuses focus.
        if (wasPaused && !acquireAudioFocus()) return TtsSeekResult.SessionInactive
        val result = queue.seekTo(messageIdHex, sentenceIndex)
        if (
            wasPaused &&
            (result == TtsSeekResult.Repositioned || result == TtsSeekResult.RepositionedAcrossMessages)
        ) {
            queue.resume()
        } else if (wasPaused) {
            // Validation can race a window replacement between the rendered
            // hit and this synchronized call. Return focus if no seek landed.
            audioFocus.release()
        }
        return result
    }

    /**
     * Resolves a deferred edge navigation once its history request settled,
     * applying [settlement] to whatever cursor the queue is holding.
     */
    @Synchronized
    internal fun settleEdgeRequest(settlement: TtsEdgeSettlement) {
        val wasSpeaking = state.value is TtsState.Speaking || state.value is TtsState.Preparing
        queue.settleEdgeRequest(settlement)
        // A settle that parks the session has nothing left to speak, so focus
        // goes back exactly as it does for a user-driven pause.
        if (wasSpeaking && state.value is TtsState.Paused) audioFocus.release()
    }

    @Synchronized
    internal fun deferForTargetSeek(): Boolean {
        targetSeekRoute = playbackSilences.capture()
        return queue.deferForTargetSeek()
    }

    /** A tap-to-jump resumes a paused session unless playback was silenced while its target loaded. */
    private fun targetSeekMayResume(): Boolean = playbackSilences.isCurrent(targetSeekRoute)

    /** Prepares off-lock and resolves the rendered sentence against that exact speech without replacing the session. */
    internal suspend fun installRenderedSeekTarget(
        request: TtsRenderedSeekRequest,
        sessionId: Long,
        isCurrent: () -> Boolean,
    ): Boolean {
        val ticket =
            synchronized(this) {
                engine?.takeIf { state.value.sessionId == sessionId && canNavigate() }?.let { it to queueLocale }
            }
        return ticket?.let { (ownerEngine, locale) ->
            prepareRenderedSeekTarget(request, locale, isCurrent)?.let { target ->
                synchronized(this) {
                    val sameOwner =
                        state.value.sessionId == sessionId && engine === ownerEngine && queueLocale == locale
                    val eligible = sameOwner && canNavigate() && isCurrent()
                    val ordinal = if (eligible) renderedSeekOrdinal(request, target) else null
                    ordinal != null && installPreparedSeekTarget(request.entry, ordinal, target)
                }
            }
        } ?: false
    }

    private suspend fun prepareRenderedSeekTarget(
        request: TtsRenderedSeekRequest,
        locale: Locale,
        isCurrent: () -> Boolean,
    ): TtsQueuedMessage? =
        withContext(preparationDispatcher) {
            val job = currentCoroutineContext()
            with(preparation) {
                request.entry.toQueuedMessage(locale) { !job.isActive || !isCurrent() }
            }
        }

    private fun renderedSeekOrdinal(
        request: TtsRenderedSeekRequest,
        target: TtsQueuedMessage,
    ): Int? =
        request.takeIf { it.canCommit() }?.let {
            target.prepared?.let(request.sentenceIndex)?.takeIf { ordinal ->
                target.chunks.any { it.sentenceIndex == ordinal }
            }
        }

    /** Commit a freshly revalidated seek target without replacing the playback session. */
    @Synchronized
    internal fun installSeekTarget(
        entry: TtsSpeakableEntry,
        sentenceOrdinal: Int,
        sessionId: Long,
        projectionId: String,
    ): Boolean {
        if (state.value.sessionId != sessionId || !canNavigate() || entry.projectionId != projectionId) return false
        return with(preparation) { entry.toQueuedMessage(queueLocale) }
            ?.takeIf { target -> target.chunks.any { it.sentenceIndex == sentenceOrdinal } }
            ?.let { target -> installPreparedSeekTarget(entry, sentenceOrdinal, target) } ?: false
    }

    /** Installs fresh target context separately from chronological retained entries. */
    private fun installPreparedSeekTarget(
        entry: TtsSpeakableEntry,
        sentenceOrdinal: Int,
        target: TtsQueuedMessage,
    ): Boolean {
        val current = queue.queuedMessagesSnapshot()
        val direction =
            if (entry.timelineAt <
                (current.firstOrNull()?.timelineAt ?: 0uL)
            ) {
                TtsHistoryDirection.Older
            } else {
                TtsHistoryDirection.Newer
            }
        val merged = TtsHistoryWindow.merge(current, listOf(target), direction, entry.messageIdHex)
        // A headphone disconnect while the target loaded paused the session;
        // the seek still moves the cursor but must not resume speech.
        val wasPaused = state.value is TtsState.Paused && targetSeekMayResume()
        if (wasPaused && !acquireAudioFocus()) return false
        val installed =
            queue.replaceWindow(
                merged,
                entry.messageIdHex,
                TtsWindowSentenceTarget.First,
                sentenceOrdinal,
                resolvedMemberCount = target.conversationMemberCount,
            )
        if (installed && wasPaused) queue.resume()
        if (!installed && wasPaused) audioFocus.release()
        return installed
    }

    /** Message ids of the queued window in playback order, empty ids included. */
    @Synchronized
    internal fun queuedMessageIds(): List<String> = queue.queuedMessagesSnapshot().map(TtsQueuedMessage::messageIdHex)

    /** Queued window in playback order, for edge-walk anchoring by id + timeline position. */
    @Synchronized
    internal fun queuedMessagesSnapshot(): List<TtsQueuedMessage> = queue.queuedMessagesSnapshot()

    /**
     * Extends an active session's window with freshly projected history and
     * repositions onto [targetMessageIdHex]. Deliberately NOT routed through
     * [boundedSpeakableEntries]: the auto-read hazard cap must not silently
     * end a history session the user is steering — this window is bounded by
     * [TTS_HISTORY_WINDOW_MAX_MESSAGES] eviction instead.
     */
    @Synchronized
    internal fun extendReadAloudWindow(
        direction: TtsHistoryDirection,
        entries: List<TtsSpeakableEntry>,
        targetMessageIdHex: String,
        targetSentence: TtsWindowSentenceTarget,
    ): Boolean {
        val incoming =
            if (canNavigate()) {
                with(
                    preparation,
                ) { entries.mapNotNull { it.toQueuedMessage(queueLocale) } }
            } else {
                emptyList()
            }
        // An empty extension has nothing to land on, so repositioning onto the
        // existing target would jump playback without adding any history.
        return if (incoming.isEmpty()) {
            false
        } else {
            val merged =
                TtsHistoryWindow.merge(
                    existing = queue.queuedMessagesSnapshot(),
                    incoming = incoming,
                    direction = direction,
                    targetMessageIdHex = targetMessageIdHex,
                )
            queue.replaceWindow(
                merged,
                targetMessageIdHex,
                targetSentence,
                resolvedMemberCount = incoming.asReversed().firstNotNullOfOrNull { it.conversationMemberCount },
            )
        }
    }

    // Navigation never acquires audio focus: while paused it only repositions
    // the queue, and speech starts again on resume().
    private fun canNavigate(): Boolean {
        val current = state.value
        return current is TtsState.Speaking || current is TtsState.Paused || current is TtsState.Preparing
    }

    /** Mixes only when peer media is active; otherwise read-aloud uses its ordinary focus contract. */
    private fun requestedFocusMode(): TtsAudioFocusMode =
        if (mediaMixEnabled() && isMediaPlaybackActive()) {
            TtsAudioFocusMode.MediaMix
        } else {
            TtsAudioFocusMode.Full
        }

    /** Reacquires the session's latched focus policy across pause and seek. */
    private fun acquireAudioFocus(mode: TtsAudioFocusMode = activeFocusMode): Boolean =
        audioFocus.acquire(
            mode = mode,
            onFocusLoss = ::pauseForFocusLoss,
            // Permanent focus loss (another app took over playback, a voice
            // note started) pauses too: interruptions must not silently
            // discard the session's position (#1484). The retained session
            // stays resumable until explicit dismissal, natural completion, or
            // a security boundary ends it.
            onOwnerSurrender = ::pauseForFocusLoss,
        )

    /** Returns focus and clears the session-specific focus policy. */
    private fun releaseTerminalAudioFocus() {
        audioFocus.release()
        activeFocusMode = TtsAudioFocusMode.Full
    }

    /** Reclaims focus for a queue left intact by a refused replacement request. */
    private fun restorePreviousFocusIfNeeded(
        hadSpeakingQueue: Boolean,
        previousFocusMode: TtsAudioFocusMode,
    ) {
        if (hadSpeakingQueue && !acquireAudioFocus(previousFocusMode)) queue.pause()
    }

    /** Accepts a current utterance start and opens its range and pace-measurement window. */
    @Synchronized
    private fun onStart(utteranceId: String?) {
        // A stale or superseded utterance cannot open a calibration window.
        val activeUtteranceId = utteranceId ?: return
        val chunk = queue.submittedChunk(activeUtteranceId) ?: return
        queue.onStarted(activeUtteranceId)
        rangeProbe.onUtteranceStart()
        val appliedRate = utteranceRates[activeUtteranceId] ?: speechRate()
        val startedAt = clock()
        pace.onStart(chunk, appliedRate, startedAt)
        activeTiming = ActiveUtteranceTiming(activeUtteranceId, startedAt, appliedRate)
        // No wall-clock word schedule: an engine may buffer or stall after onStart.
        // The existing sentence passage stays until a usable native range arrives.
    }

    @Synchronized
    private fun onDone(utteranceId: String?) {
        // Measure before the queue advances: submittedChunk validates that this
        // utterance is the one actually speaking, in the current generation.
        val chunk = queue.submittedChunk(utteranceId)
        if (chunk != null) {
            val timing = activeTiming?.takeIf { it.utteranceId == utteranceId }
            if (timing != null) activeTiming = null
            utteranceId?.let(utteranceRates::remove)
            pace.onDone(chunk, timing, state.value.chunkCount)
            if (rangeProbe.onUtteranceDone(chunk.answerableLength())) {
                timingStore?.setRangeVerdict(rangeVerdictKey, false)
            }
        }
        queue.onDone(utteranceId)
    }

    @Synchronized
    private fun onError(
        utteranceId: String?,
        errorCode: Int,
    ) {
        // Only the active utterance may clear its measurement: a stale
        // callback delivered after a requeue must not clear the timing measurement
        // for the utterance that replaced it.
        if (queue.submittedChunk(utteranceId) != null) {
            if (activeTiming?.utteranceId == utteranceId) activeTiming = null
            utteranceId?.let(utteranceRates::remove)
        }
        queue.onError(utteranceId, errorCode)
    }

    @Synchronized
    private fun onRangeStart(
        utteranceId: String?,
        start: Int,
        end: Int,
        frame: Int,
    ) {
        // Only an active callback that maps to a visible word proves range
        // capability. Stale, zero-width, partial, or unmappable callbacks must
        // not establish timing capability or poison the persisted engine verdict.
        val application =
            queue.onRangeStart(
                utteranceId,
                start,
                end,
                frame,
            )
        if (application != TtsPlaybackQueue.RangeApplication.VisibleWord) return
        confirmTtsRangeCapability(rangeProbe, timingStore, rangeVerdictKey)
    }

    @Synchronized
    private fun onStop(
        utteranceId: String?,
        interrupted: Boolean,
    ) {
        // Same staleness rule as onError: see there.
        if (queue.submittedChunk(utteranceId) != null) {
            if (activeTiming?.utteranceId == utteranceId) activeTiming = null
            utteranceId?.let(utteranceRates::remove)
        }
        queue.onStopped(utteranceId, interrupted)
    }

    private fun stopForEngineReplacement() {
        preparationRequests.advance()
        when (state.value) {
            is TtsState.Speaking, is TtsState.Preparing -> {
                queue.stop()
                audioFocus.release()
            }

            is TtsState.Paused,
            is TtsState.Error,
            -> queue.stop()

            is TtsState.Idle -> engine?.stop()
        }
    }

    val effectiveSpeechLocale: Locale? get() = if (canNavigate()) queueLocale else null

    /** The exact session-owned table used by the engine, shared with visible hit testing. */
    @Synchronized
    internal fun preparedSpeechFor(
        messageIdHex: String,
        projectionId: String?,
    ): PreparedSpeechMessage? =
        queue
            .queuedMessagesSnapshot()
            .firstOrNull {
                it.messageIdHex == messageIdHex &&
                    it.projectionId == projectionId
            }?.prepared

    /** One active session's exact renderer coordinates, never a newly resolved profile projection. */
    @Synchronized
    internal fun presentationEntryFor(
        sessionId: Long,
        messageIdHex: String,
        projectionId: String,
        sourceText: String?,
    ): TtsSpeakableEntry? {
        val current = state.value
        if (current.sessionId != sessionId ||
            current.passage?.messageIdHex != messageIdHex ||
            current.passage?.projectionId != projectionId
        ) {
            return null
        }
        return queue
            .queuedMessagesSnapshot()
            .firstOrNull { it.messageIdHex == messageIdHex && it.projectionId == projectionId }
            ?.presentationEntry
            ?.takeIf { sourceText != null && it.sourceText == sourceText }
    }
}

internal const val TTS_PREVIEW_MAX_LENGTH = 120

/** An engine and audio focus claimed for a prepared start, before its language preflight runs off the lock. */
private class LanguagePreflight(
    val engine: TtsSpeechEngine,
    val focus: TtsStartFocus,
    val generation: Long,
)

/** A prepared start whose language preflight passed: [languageStatus] is what [engine] answered for the language. */
private class PreparationTicket(
    val generation: Long,
    val engine: TtsSpeechEngine,
    val locale: Locale,
    val languageStatus: Int,
)
