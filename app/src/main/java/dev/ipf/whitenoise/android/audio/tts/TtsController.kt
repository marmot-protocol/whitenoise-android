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
 * Process-wide read-aloud controller. Engine lifecycle and trust selection stay with the engine
 * resolver; this class owns text chunking and playback state. Word position comes only from usable
 * engine range callbacks; elapsed time never infers word motion during startup or stalls.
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
    stallWatchdogFactory: ((Long, Long, Int) -> Unit) -> TtsPlaybackStallWatchdog = {
        TtsPlaybackStallWatchdog(onStall = it)
    },
) {
    private companion object {
        const val MIN_SPEECH_VOLUME = 0f
        const val MAX_SPEECH_VOLUME = 1f
    }

    // Every focus request and release below goes through this wrapper, so the
    // headphone-disconnect listener lives exactly as long as the focus hold.
    private val audioFocus = TtsNoisyRouteFocus(audioFocus, noisyRoutes, ::pauseForNoisyRoute)

    /** Advanced by each silence (pause, interruption, focus loss, noisy route); an in-flight seek cannot resume. */
    private val playbackSilences = StalenessGuard()

    /** Silence generation captured when a target seek was deferred, or null when none is deferred. */
    private var targetSeekRoute: Long? = null

    private val stallWatchdog = stallWatchdogFactory(::handlePlaybackStall)

    /** True while the headphone-disconnect listener is registered. */
    internal val listensForNoisyRoute: Boolean get() = audioFocus.listening

    private val preparation = TtsQueuePreparation(maxChunkLength)

    private var engine: TtsSpeechEngine? = null
    private var engineKey: String = ""
    private val rangeProbe = TtsRangeCapabilityProbe()
    private val pace = TtsPaceTracker(timingStore, { engineKey }, clock)
    private val utterances = TtsUtteranceTracking()
    private var batchSpeechRate: Float? = null
    private var activeTiming: ActiveUtteranceTiming? = null
    internal var onRecoverQuarantinedEngine: (() -> Boolean)? = null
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
                stallWatchdog.cancel()
                utterances.clear()
                activeTiming = null
                // Preserve calibration opener and bootstrap state across queue replacement.
                pace.onQueueReplaced()
                engine?.stop()
            },
            enqueue = ::enqueueChunk,
            onTerminal = ::releaseTerminalAudioFocus,
            onInterrupted = {
                stallWatchdog.cancel()
                playbackSilences.advance()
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

    private fun enqueueChunk(
        chunk: TtsChunk,
        utteranceId: String,
    ): Int {
        val activeEngine = engine?.takeUnless(TtsSpeechEngine::isQuarantined) ?: return TextToSpeech.ERROR
        val appliedRate = batchSpeechRate ?: speechRate()
        activeEngine.setSpeechRate(appliedRate)
        utterances.rates[utteranceId] = appliedRate
        val result =
            if (activeFocusMode == TtsAudioFocusMode.MediaMix) {
                activeEngine.speak(
                    chunk.text,
                    utteranceId,
                    mediaMixVolume().coerceIn(MIN_SPEECH_VOLUME, MAX_SPEECH_VOLUME),
                )
            } else {
                activeEngine.speak(chunk.text, utteranceId)
            }
        if (result != TextToSpeech.SUCCESS) {
            utterances.rates.remove(utteranceId)
        } else {
            onChunkSubmitted(activeEngine, chunk.index, utteranceId, appliedRate)
        }
        return result
    }

    private fun onChunkSubmitted(
        activeEngine: TtsSpeechEngine,
        chunkIndex: Int,
        utteranceId: String,
        appliedRate: Float,
    ) {
        val activeChunk = chunkIndex == state.value.chunkIndex
        utterances.armAfterSubmit(
            stallWatchdog,
            playbackCallbackGeneration(),
            chunkIndex,
            activeChunk,
            activeEngine.reportsAsyncAcceptance,
        )
        if (!activeChunk) return
        val speed =
            if (activeEngine.reportsConfirmedSpeechRate) {
                activeEngine.confirmedSpeechRateFor(utteranceId)
            } else {
                appliedRate
            }
        syncPlaybackSpeed(speed)
    }

    /** Approximate seconds until the active message finishes at the current voice pace and rate. */
    @Synchronized
    fun estimatedMessageRemainingSeconds(): Int? =
        queue.estimatedMessageRemainingSeconds(
            pace.msPerUnitAt1x,
            audibleSpeechRate(),
        )

    /**
     * The rate the audible utterance actually started at; pending changes land at the next boundary.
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
            stopQueueAndFocus(stopIdleEngine = true)
            this.engine?.clearCallbacks()
        }
        this.engine = engine
        resetEngineState(engineKey)
        pace.resetCalibration()
        engine.setCallbacks(::onStart, ::onDone, ::onError, ::onRangeStart, ::onStop)
        engine.onUtteranceAccepted = ::onUtteranceAccepted
    }

    @Synchronized
    internal fun detachEngine() {
        if (engine == null) return
        stopQueueAndFocus(stopIdleEngine = true)
        engine?.clearCallbacks()
        engine = null
        resetEngineState("")
        syncPlaybackSpeed()
    }

    private fun resetEngineState(newEngineKey: String) {
        engineKey = newEngineKey
        rangeProbe.restore(null)
        capabilityLocale = null
        rangeVerdictKey = ""
        utterances.clear()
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
        val activeEngine = engine?.takeUnless(TtsSpeechEngine::isQuarantined)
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
        targetSeekRoute = null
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
        val activeEngine = engine?.takeUnless(TtsSpeechEngine::isQuarantined)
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

    /** Applies changed speech rate at the next sentence boundary. */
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
        when (val current = state.value) {
            is TtsState.Speaking -> {
                playbackSilences.advance()
                queue.pause()
                audioFocus.release()
                syncPlaybackSpeed()
            }
            is TtsState.Preparing -> {
                if (current.retained !is TtsState.Speaking) return
                playbackSilences.advance()
                queue.pauseParked()
                audioFocus.release()
                syncPlaybackSpeed()
            }
            else -> Unit
        }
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

    /** Headphones disconnected: pause speech/parked seek or cancel a first start preparing. */
    @Synchronized
    private fun pauseForNoisyRoute() = silencePlayback()

    /** Audio focus lost or surrendered: silence speech and pending preparation (#3708). */
    @Synchronized
    private fun pauseForFocusLoss() = silencePlayback()

    /** Stops every state that could still produce speech and keeps an in-flight seek from resuming. */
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
        when {
            state.value !is TtsState.Paused -> Unit
            engine?.isQuarantined == true ->
                if (onRecoverQuarantinedEngine?.invoke() != true) {
                    lastStartFailure = TtsStartFailure.EngineUnavailable
                    queue.reportPausedError(TtsError.Synthesis)
                }
            !acquireAudioFocus() -> {
                lastStartFailure = TtsStartFailure.AudioFocusDenied
                queue.reportPausedError(TtsError.AudioFocusDenied)
            }
            else -> {
                lastStartFailure = TtsStartFailure.None
                queue.resume()
                syncPlaybackSpeed()
            }
        }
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
    fun stop() = stopQueueAndFocus(stopIdleEngine = false)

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
        val canResumeNow = wasPaused && engine?.isQuarantined != true
        // A tap-to-jump is a playback intent. Do not silently move the paused cursor when focus is denied.
        if (canResumeNow && !acquireAudioFocus()) {
            lastStartFailure = TtsStartFailure.AudioFocusDenied
            queue.reportPausedError(TtsError.AudioFocusDenied)
            return TtsSeekResult.SessionInactive
        }
        val result = queue.seekTo(messageIdHex, sentenceIndex)
        val moved = result == TtsSeekResult.Repositioned || result == TtsSeekResult.RepositionedAcrossMessages
        if (wasPaused && moved) {
            if (canResumeNow) queue.resume() else onRecoverQuarantinedEngine?.invoke()
        } else if (canResumeNow) {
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
        targetSeekRoute = null
        queue.settleEdgeRequest(settlement)
        if (state.value !is TtsState.Speaking) stallWatchdog.cancel()
        if (wasSpeaking && state.value is TtsState.Paused && !preflights.holdsFocus) audioFocus.release()
        syncPlaybackSpeed()
    }

    @Synchronized
    internal fun deferForTargetSeek(): Boolean {
        targetSeekRoute = playbackSilences.capture()
        return queue.deferForTargetSeek()
    }

    /** A tap-to-jump resumes a paused session unless playback was silenced while its target loaded. */
    internal fun mayResumeSeek(route: Long?): Boolean = route == null || playbackSilences.isCurrent(route)

    internal val currentEngine: TtsSpeechEngine? get() = engine
    internal val currentQueueLocale: Locale get() = queueLocale
    internal val currentQueue: TtsPlaybackQueue get() = queue
    internal val currentPreparation: TtsQueuePreparation get() = preparation
    internal val currentPreparationDispatcher: CoroutineDispatcher get() = preparationDispatcher

    internal fun captureSeekRoute(): Long = targetSeekRoute ?: playbackSilences.capture()

    internal fun clearSeekRoute() {
        targetSeekRoute = null
    }

    internal fun canNavigateNow(): Boolean = canNavigate()

    internal fun acquireFocusForSeek(): Boolean = acquireAudioFocus()

    internal fun releaseFocusForSeek() = audioFocus.release()

    internal fun recordStartFailure(failure: TtsStartFailure) {
        lastStartFailure = failure
    }

    /** Message ids of the queued window in playback order, empty ids included. */
    @Synchronized
    internal fun queuedMessageIds(): List<String> = queue.queuedMessagesSnapshot().map(TtsQueuedMessage::messageIdHex)

    /** Queued window in playback order, for edge-walk anchoring by id + timeline position. */
    @Synchronized
    internal fun queuedMessagesSnapshot(): List<TtsQueuedMessage> = queue.queuedMessagesSnapshot()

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
            // Permanent focus loss pauses too so interruptions keep the session's position (#1484).
            onOwnerSurrender = ::pauseForFocusLoss,
        )

    /** Returns focus, unless a pending start now holds it with its headphone listener, and clears the focus policy. */
    private fun releaseTerminalAudioFocus() {
        stallWatchdog.cancel()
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

    /** Arms callback-silence startup once an async engine handoff confirms framework speak acceptance. */
    @Synchronized
    private fun onUtteranceAccepted(utteranceId: String) {
        val index = queue.submittedIndexInCurrentGeneration(utteranceId) ?: return
        val activeChunk = index == state.value.chunkIndex
        utterances.onAccepted(stallWatchdog, playbackCallbackGeneration(), index, activeChunk)
        if (activeChunk) syncPlaybackSpeed()
    }

    /** Accepts a current utterance start, or records early start evidence for a buffered successor. */
    @Synchronized
    private fun onStart(utteranceId: String?) {
        val activeUtteranceId = utteranceId ?: return
        val chunk = queue.submittedChunk(activeUtteranceId)
        if (chunk == null) {
            queue.bufferedSubmittedChunk(activeUtteranceId)?.let { future ->
                utterances.markEarlyStarted(playbackCallbackGeneration(), future.index)
            }
            return
        }
        val gen = playbackCallbackGeneration()
        utterances.markStarted(gen, chunk.index)
        queue.onStarted(activeUtteranceId)
        rangeProbe.onUtteranceStart()
        val confirmedRate = confirmedRateFor(activeUtteranceId)
        val startedAt = clock()
        activeTiming =
            confirmedRate?.let {
                pace.onStart(chunk, it, startedAt)
                ActiveUtteranceTiming(activeUtteranceId, startedAt, it)
            }
        stallWatchdog.armTerminal(gen, state.value.chunkIndex, chunk.text.length, conservativeRateFor(confirmedRate))
        syncPlaybackSpeed(confirmedRate)
    }

    private fun confirmedRateFor(utteranceId: String): Float? =
        if (engine?.reportsConfirmedSpeechRate == true) {
            engine?.confirmedSpeechRateFor(utteranceId)
        } else {
            utterances.rates[utteranceId] ?: speechRate()
        }

    private fun conservativeRateFor(confirmedRate: Float?): Float = confirmedRate ?: minOf(speechRate(), 1.0f)

    @Synchronized
    private fun onDone(utteranceId: String?) {
        val generationBefore = playbackCallbackGeneration()
        val chunk = queue.submittedChunk(utteranceId)
        if (chunk != null) {
            val timing = activeTiming?.takeIf { it.utteranceId == utteranceId }
            if (timing != null) activeTiming = null
            pace.onDone(chunk, timing, state.value.chunkCount)
            if (rangeProbe.needsUtteranceEvidence && rangeProbe.onUtteranceDone(chunk.answerableLength())) {
                timingStore?.setRangeVerdict(rangeVerdictKey, false)
            }
        }
        when (val outcome = queue.onDone(utteranceId)) {
            TtsDoneOutcome.Ignored, TtsDoneOutcome.Buffered -> return
            is TtsDoneOutcome.Parked -> finishRetiredGeneration(generationBefore, outcome.completedIndices)
            is TtsDoneOutcome.Completed -> finishRetiredGeneration(generationBefore, outcome.completedIndices)
            is TtsDoneOutcome.Advanced -> onAdvancedToNextChunk(generationBefore, outcome)
        }
        syncPlaybackSpeed()
    }

    private fun finishRetiredGeneration(
        generation: Long,
        completedIndices: IntRange,
    ) {
        utterances.retireCompleted(generation, completedIndices)
        activeTiming = null
        stallWatchdog.cancel()
    }

    private fun onAdvancedToNextChunk(
        generationBefore: Long,
        outcome: TtsDoneOutcome.Advanced,
    ) {
        utterances.retireCompleted(generationBefore, outcome.completedIndices)
        activeTiming = null
        if (playbackCallbackGeneration() != generationBefore) return
        val nextIndex = outcome.chunkIndex
        val nextId = formatTtsUtteranceId(generationBefore, nextIndex)
        utterances.armAfterAdvance(
            stallWatchdog,
            generationBefore,
            nextIndex,
            engine?.reportsAsyncAcceptance == true,
        ) {
            queue.onStarted(nextId)
            rangeProbe.onUtteranceStart()
            val rate = conservativeRateFor(confirmedRateFor(nextId))
            stallWatchdog.armTerminal(generationBefore, nextIndex, queue.chunkTextLength(nextIndex) ?: 0, rate)
        }
    }

    private fun handlePlaybackStall(
        token: Long,
        stalledGeneration: Long,
        stalledChunkIndex: Int,
    ) {
        val stalledEngine =
            synchronized(this) {
                val active = stallWatchdog.consumeIfCurrent(token, stalledGeneration, stalledChunkIndex)
                if (!active || !queue.canStall(stalledGeneration, stalledChunkIndex)) {
                    null
                } else {
                    // Establish quarantine before publishing Paused so an immediate Stop cannot block on a wedged gate.
                    (engine as? AndroidTtsSpeechEngine)?.quarantineNow()
                    queue.onStalled(stalledGeneration, stalledChunkIndex)
                    utterances.clear()
                    activeTiming = null
                    pace.onQueueReplaced()
                    engine
                }
            }
        stalledEngine?.onPlaybackStalled()
    }

    @Synchronized
    private fun onError(
        utteranceId: String?,
        errorCode: Int,
    ) {
        // Only the active utterance may clear its timing measurement.
        if (queue.submittedChunk(utteranceId) != null) {
            if (activeTiming?.utteranceId == utteranceId) activeTiming = null
            utteranceId?.let(utterances.rates::remove)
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
        val application = queue.onRangeStart(utteranceId, start, end, frame)
        if (application == TtsPlaybackQueue.RangeApplication.Stale) return
        if (utterances.advanceRangeStart(start)) {
            val gen = playbackCallbackGeneration()
            val chunkIndex = state.value.chunkIndex
            val remainingChars = ((queue.chunkTextLength(chunkIndex) ?: 0) - start).coerceAtLeast(1)
            val rate = conservativeRateFor(confirmedRateFor(formatTtsUtteranceId(gen, chunkIndex)))
            stallWatchdog.armRangeActivity(gen, chunkIndex, remainingChars, rate)
        }
        if (application == TtsPlaybackQueue.RangeApplication.VisibleWord) {
            confirmTtsRangeCapability(rangeProbe, timingStore, rangeVerdictKey)
        }
    }

    @Synchronized
    private fun onStop(
        utteranceId: String?,
        interrupted: Boolean,
    ) {
        // Same staleness rule as onError: see there.
        if (queue.submittedChunk(utteranceId) != null) {
            if (activeTiming?.utteranceId == utteranceId) activeTiming = null
            utteranceId?.let(utterances.rates::remove)
        }
        queue.onStopped(utteranceId, interrupted)
        syncPlaybackSpeed()
    }

    /** Publishes the real applied utterance speed while speaking and 0f when paused, unknown, or inactive. */
    private fun syncPlaybackSpeed(rate: Float? = null) {
        val current = state.value
        mutableAppliedPlaybackSpeed.value =
            if (current is TtsState.Speaking) {
                val activeId = formatTtsUtteranceId(queue.callbackGeneration, current.chunkIndex)
                val fallback = activeTiming?.rate ?: utterances.rates[activeId] ?: speechRate()
                resolvePublishedPlaybackSpeed(engine, activeId, rate, fallback)
            } else {
                0f
            }
    }

    private fun stopQueueAndFocus(stopIdleEngine: Boolean) {
        cancelPendingStart()
        preparationRequests.advance()
        targetSeekRoute = null
        stallWatchdog.cancel()
        when (state.value) {
            is TtsState.Speaking, is TtsState.Preparing -> {
                queue.stop()
                audioFocus.release()
            }
            is TtsState.Paused, is TtsState.Error -> queue.stop()
            is TtsState.Idle -> if (stopIdleEngine) engine?.stop()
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
