package dev.ipf.whitenoise.android.audio.tts

import android.os.SystemClock
import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.audio.NoisyAudioRouteRegistrar
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedRenderedHit
import dev.ipf.whitenoise.android.audio.tts.speech.PreparedSpeechMessage
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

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
    private val playbackSilences = StalenessGuard()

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
    private var batchSpeechRate: Float? = null
    private var activeTiming: ActiveUtteranceTiming? = null
    private val mutableAppliedPlaybackSpeed = MutableStateFlow(0f)
    internal val appliedPlaybackSpeed: StateFlow<Float> = mutableAppliedPlaybackSpeed.asStateFlow()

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
                    val appliedRate = batchSpeechRate ?: speechRate()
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
                    } else if (chunk.index == state.value.chunkIndex) {
                        syncPlaybackSpeed(appliedRate)
                    }
                    result
                } ?: TextToSpeech.ERROR
            },
            onTerminal = ::releaseTerminalAudioFocus,
            onInterrupted = {
                this.audioFocus.release()
                syncPlaybackSpeed()
            },
            onEnqueueBatch = { submit ->
                batchSpeechRate = speechRate()
                try {
                    submit()
                } finally {
                    batchSpeechRate = null
                }
            },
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

    private val preparationRequests = StalenessGuard()

    /** Prepared starts applying their language off this lock. A newer start, a stop or a silence ends a claim. */
    private val preflights =
        TtsStartPreflights(preparationRequests, preparationDispatcher, this, ::endPendingStart)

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
        syncPlaybackSpeed()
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
        cancelPendingStart()
        preparationRequests.advance()
        return speakPrepared(entries, locale, startSentenceIndex)
    }

    /** Starts [entries]; a prepared start passes the [preparedStatus] its preflight got off this lock. */
    private fun speakPrepared(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        startSentenceIndex: Int,
        preparedMessages: List<TtsQueuedMessage>? = null,
        preparedStatus: Int? = null,
    ): Boolean {
        lastStartFailure = TtsStartFailure.None
        val activeEngine = engine
        val messages =
            if (activeEngine == null) {
                lastStartFailure = TtsStartFailure.EngineUnavailable
                null
            } else {
                prepareFocus(entries)?.let { focus ->
                    prepareStartMessages(activeEngine, entries, locale, preparedMessages, preparedStatus, focus)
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

    /** Applies [locale] unless [preparedStatus] holds the answer, and builds messages for its language. */
    private fun prepareStartMessages(
        activeEngine: TtsSpeechEngine,
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        preparedMessages: List<TtsQueuedMessage>?,
        preparedStatus: Int?,
        focus: TtsStartFocus,
    ): List<TtsQueuedMessage>? {
        val languageStatus = preparedStatus ?: activeEngine.setLanguage(locale)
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
            syncPlaybackSpeed()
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
            } ?: return false
        // The claim's placeholder is this start's session from here on, so the foreground service and its media
        // session Stop bind to it before the language check rather than after. The language is then applied off
        // this lock and the caller's thread, and only a claim that still holds gets a ticket.
        val ticket =
            if (onPreparing()) {
                preflights.ticket(
                    preflight,
                    locale,
                    stillOwned = { isCurrent() && engine === preflight.engine },
                    onUnsupported = { lastStartFailure = TtsStartFailure.UnsupportedLanguage },
                ) { effective ->
                    activeFocusMode = preflight.focusMode
                    queueLocale = effective
                }
            } else {
                synchronized(this) { preflights.drop(preflight) }
                null
            }
        return ticket?.let { held ->
            try {
                completePreparation(held, entries, startSentenceIndex, startRenderedHit, isCurrent)
            } finally {
                synchronized(this) {
                    if (preparationRequests.isCurrent(held.generation) && state.value is TtsState.Preparing) stop()
                }
            }
        } ?: false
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
        val (messages, resolvedStart) =
            prepareStartEntriesOffLock(
                preparation = preparation,
                dispatcher = preparationDispatcher,
                request =
                    TtsStartPreparationRequest(
                        entries = entries,
                        locale = ticket.locale,
                        startSentenceIndex = startSentenceIndex,
                        startRenderedHit = startRenderedHit,
                        isCancelled = { !preparationRequests.isCurrent(ticket.generation) },
                    ),
            )
        if (resolvedStart == null) return false
        return synchronized(this) {
            val currentOwner = isCurrent() && preparationRequests.isCurrent(ticket.generation)
            if (!currentOwner ||
                engine !== ticket.engine ||
                (ticket.engine.effectiveLocale ?: ticket.locale) != ticket.locale
            ) {
                return@synchronized false
            }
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
     * Claims the engine and focus for a prepared start under this lock. The new start replaces whatever was playing
     * or preparing: that ends here, and a placeholder session keeps Stop available while the new language is applied
     * with nothing audible and no other session able to play.
     */
    private fun claimLanguagePreflight(entries: List<TtsSpeakableEntry>): LanguagePreflight? =
        validatedEngine(entries)?.let { activeEngine ->
            // An earlier start still applying its language or preparing its text can no longer begin, but keeps
            // its focus and headphone listener through the request, so a disconnect already on its way still lands.
            val superseding = state.value is TtsState.Preparing
            if (superseding) preflights.supersede()
            val focus = TtsStartFocus(requestedFocusMode(), activeFocusMode, state.value is TtsState.Speaking)
            if (acquireAudioFocus(focus.requestedMode)) {
                preflights.claim(activeEngine, focus.requestedMode).also {
                    queue.beginTextPreparation()
                    syncPlaybackSpeed()
                }
            } else {
                lastStartFailure = TtsStartFailure.AudioFocusDenied
                // A refusal also drops the headphone listener, so what was preparing is silenced as on a focus loss.
                if (superseding) {
                    silencePlayback()
                } else {
                    restorePreviousFocusIfNeeded(focus.wasSpeaking, focus.previousMode)
                }
                null
            }
        }

    /** Prepares one entry off-lock under [locale] so callers avoid text chunking on Main or under this monitor. */
    internal fun prepareQueuedMessage(
        entry: TtsSpeakableEntry,
        locale: Locale,
        isCancelled: () -> Boolean = { false },
    ): TtsQueuedMessage? = with(preparation) { entry.toQueuedMessage(locale, isCancelled) }

    /** Appends more messages to an active read-aloud session (auto-read). */
    @Synchronized
    fun appendSpeech(
        entry: TtsSpeakableEntry,
        // Retained for callers; appends must use the active session's resolved locale.
        @Suppress("UnusedParameter") locale: Locale,
    ): Boolean = appendPreparedSpeech(entry, prepared = null, preparedLocale = null)

    /** Appends a pre-prepared entry when [preparedLocale] still matches the active session, re-preparing on drift. */
    @Synchronized
    internal fun appendPreparedSpeech(
        entry: TtsSpeakableEntry,
        prepared: TtsQueuedMessage?,
        preparedLocale: Locale?,
    ): Boolean {
        val message =
            if (preparedLocale == queueLocale) {
                prepared
            } else {
                with(preparation) { entry.toQueuedMessage(queueLocale) }
            }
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
        syncPlaybackSpeed()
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
        cancelPendingStart()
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
        syncPlaybackSpeed()
    }

    @Synchronized
    fun resume() {
        if (state.value !is TtsState.Paused) return
        if (!acquireAudioFocus()) {
            lastStartFailure = TtsStartFailure.AudioFocusDenied
            queue.reportPausedError(TtsError.AudioFocusDenied)
            return
        }
        lastStartFailure = TtsStartFailure.None
        queue.resume()
        syncPlaybackSpeed()
    }

    /** Cancels a start still applying its language, ending its placeholder session and giving back its focus. */
    private fun cancelPendingStart() {
        if (preflights.cancel()) endPendingStart()
    }

    /** Ends a pending start's placeholder session and gives back the focus it claimed. */
    private fun endPendingStart() {
        queue.stop()
        audioFocus.release()
        syncPlaybackSpeed()
    }

    @Synchronized
    fun stop() {
        cancelPendingStart()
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
        syncPlaybackSpeed()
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
        // A settle that parks the session has nothing left to speak, so focus goes back as for a user-driven
        // pause, unless a pending start now holds it with its headphone listener.
        if (wasSpeaking && state.value is TtsState.Paused && !preflights.holdsFocus) audioFocus.release()
        syncPlaybackSpeed()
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
            preparation
                .prepareRenderedSeekTargetOffLock(preparationDispatcher, request, locale, isCurrent)
                ?.let { target ->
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

    /** Commit a freshly revalidated seek target without replacing the playback session. */
    @Synchronized
    internal fun installSeekTarget(
        entry: TtsSpeakableEntry,
        sentenceOrdinal: Int,
        sessionId: Long,
        projectionId: String,
        prepared: PreparedTtsMessage? = null,
    ): Boolean {
        if (state.value.sessionId != sessionId || !canNavigate() || entry.projectionId != projectionId) return false
        val queued =
            if (prepared != null && prepared.locale == queueLocale) {
                prepared.message
            } else {
                with(preparation) { entry.toQueuedMessage(queueLocale) }
            }
        return queued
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
        prepared: PreparedTtsWindowExtension? = null,
    ): Boolean {
        val incoming =
            when {
                !canNavigate() -> emptyList()
                prepared != null && prepared.locale == queueLocale -> prepared.messages
                else -> with(preparation) { entries.mapNotNull { it.toQueuedMessage(queueLocale) } }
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
        // A start's empty placeholder has nothing to navigate; a session parked for a seek still does.
        return current is TtsState.Speaking ||
            current is TtsState.Paused ||
            (current is TtsState.Preparing && current.retained is TtsState.Speaking)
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

    /** Returns focus, unless a pending start now holds it with its headphone listener, and clears the focus policy. */
    private fun releaseTerminalAudioFocus() {
        if (!preflights.holdsFocus) audioFocus.release()
        activeFocusMode = TtsAudioFocusMode.Full
        syncPlaybackSpeed()
    }

    /** Reclaims focus for a queue left intact by a refused replacement request. */
    private fun restorePreviousFocusIfNeeded(
        hadSpeakingQueue: Boolean,
        previousFocusMode: TtsAudioFocusMode,
    ) {
        if (hadSpeakingQueue && !acquireAudioFocus(previousFocusMode)) {
            queue.pause()
            syncPlaybackSpeed()
        }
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
        syncPlaybackSpeed(appliedRate)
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
            if (rangeProbe.needsUtteranceEvidence && rangeProbe.onUtteranceDone(chunk.answerableLength())) {
                timingStore?.setRangeVerdict(rangeVerdictKey, false)
            }
        }
        queue.onDone(utteranceId)
        syncPlaybackSpeed()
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
        syncPlaybackSpeed()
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
        syncPlaybackSpeed()
    }

    /** Publishes the real applied utterance speed while speaking and 0f when paused or inactive. */
    private fun syncPlaybackSpeed(rate: Float? = null) {
        val current = state.value
        mutableAppliedPlaybackSpeed.value =
            if (current is TtsState.Speaking) {
                rate ?: activeTiming?.rate
                    ?: utteranceRates[formatTtsUtteranceId(queue.callbackGeneration, current.chunkIndex)]
                    ?: speechRate()
            } else {
                0f
            }
    }

    private fun stopForEngineReplacement() {
        cancelPendingStart()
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
        syncPlaybackSpeed()
    }

    val effectiveSpeechLocale: Locale? get() = if (canNavigate()) queueLocale else null

    /** The exact session-owned table used by the engine, shared with visible hit testing. */
    internal fun preparedSpeechFor(
        messageIdHex: String,
        projectionId: String?,
    ): PreparedSpeechMessage? = resolvePreparedSpeechFor(this, messageIdHex, projectionId)

    /** One active session's exact renderer coordinates, never a newly resolved profile projection. */
    internal fun presentationEntryFor(
        sessionId: Long,
        messageIdHex: String,
        projectionId: String,
        sourceText: String?,
    ): TtsSpeakableEntry? = resolvePresentationEntryFor(this, sessionId, messageIdHex, projectionId, sourceText)
}
