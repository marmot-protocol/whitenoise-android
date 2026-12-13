package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure message-aware sentence queue. The Android TTS owner supplies the two
 * engine operations so queue/progress behavior remains deterministic in tests.
 */
@Suppress("LargeClass") // Navigation, edge deferral, and progress share one stateful queue.
internal class TtsPlaybackQueue(
    private val stopEngine: () -> Unit,
    private val enqueue: (chunk: TtsChunk, utteranceId: String) -> Int,
    private val onTerminal: () -> Unit = {},
    private val onInterrupted: () -> Unit = {},
    private val onEnqueueBatch: ((() -> Unit) -> Unit) = { it() },
) {
    private val _state = MutableStateFlow<TtsState>(TtsState.Idle())
    val state: StateFlow<TtsState> = _state.asStateFlow()

    private var messages: List<TtsQueuedMessage> = emptyList()
    private var projection = TtsQueueProjection.EMPTY
    private val chunks: List<TtsChunk>
        get() = projection.chunks
    private val messageSentenceCount: List<Int>
        get() = projection.messageSentenceCount
    private var currentIndex = 0

    /** Exclusive upper bound of chunks already submitted to [enqueue] in the current generation. */
    private var nextEnqueueIndex = 0
    private val playbackCallbacks = StalenessGuard()

    /** Current utterance token embedded in platform callback identifiers. */
    private val generation: Long
        get() = playbackCallbacks.capture()

    /** Returns the generation that a temporary playback handoff must retain. */
    internal val callbackGeneration: Long
        get() = generation

    // staleness-exempt: observable progress version published to Compose state.
    private var messageProgressGeneration = 0L
    private var playbackSessionId: Long = 0L
    private var nextPlaybackSessionId: Long = 0L
    private val rangeTracker = TtsRangeTracker()
    private var refreshAtNextBoundary = false
    private var announceSenderForCurrentMessage = false
    private var senderAnnouncedAtMessageIndex: Int? = null
    private var pendingResumeAnnouncement: SenderAnnouncement? = null
    private var messageIndexAtPause: Int? = null
    private var conversationMemberCount: Int? = null
    private var lastSpokenSenderKey: String? = null

    // Stamped edge-deferral tokens; every reset advances the generation so late resolves are inert.
    // staleness-exempt: captured playback-guard tokens, not counter owners.
    private var edgeRequestGeneration: Long? = null
    private var parkedTerminalGeneration: Long? = null
    private var targetSeekGeneration: Long? = null
    private val bufferedCompletions = mutableSetOf<Int>()
    private val progress = TtsPlaybackProgress()

    /** Best-effort remaining time for the active message using the calibrated voice pace. */
    internal fun estimatedMessageRemainingSeconds(
        msPerUnitAt1x: Double,
        rate: Float,
    ): Int? {
        val active = _state.value
        if (active !is TtsState.Speaking && active !is TtsState.Paused) return null
        val units = projection.messageWeightedLength(active.messageIndex)
        return if (units <= 0) {
            null
        } else {
            val remainingUnits =
                units *
                    (1.0 - active.messageProgressFraction.coerceIn(0f, 1f))
            val millis = remainingUnits * msPerUnitAt1x / rate.coerceIn(0.1f, 10f)
            val seconds = kotlin.math.ceil(millis / 1_000.0).toInt()
            seconds.coerceAtLeast(0)
        }
    }

    /** How a repositioned target treats its message's sender announcement. */
    private enum class SenderAnnouncement {
        // The target crossed into another message: announce its sender once.
        Announce,

        // The target stayed inside its message: never repeat the announcement.
        Suppress,

        // Not a user navigation: keep the sender-change playback heuristic.
        Natural,
    }

    /**
     * Applies changed enqueue-time parameters (speech rate) at the next chunk
     * boundary. The queue pre-buffers up to [TTS_ENQUEUE_LOOKAHEAD_CHUNKS]
     * upcoming utterances, so without a re-queue a mid-playback change would
     * miss those buffered chunks; re-queueing at the boundary keeps speech unbroken.
     */
    fun refreshPendingChunksAtNextBoundary() {
        if (_state.value is TtsState.Speaking) refreshAtNextBoundary = true
    }

    fun beginTextPreparation() {
        stop()
        playbackSessionId = nextPlaybackSessionId++
        _state.value = TtsState.Preparing(TtsState.Idle(sessionId = playbackSessionId))
    }

    /** Replaces playback with [messages] and starts a fresh callback lifetime. */
    fun start(
        messages: List<TtsQueuedMessage>,
        startSentenceIndex: Int = 0,
    ) {
        playbackCallbacks.advance()
        stopEngine()
        messageProgressGeneration += 1
        if (_state.value !is TtsState.Preparing || _state.value.chunkCount != 0) {
            playbackSessionId = nextPlaybackSessionId++
        }
        rangeTracker.clear()
        bufferedCompletions.clear()
        refreshAtNextBoundary = false
        replaceMessages(messages)
        conversationMemberCount = messages.firstOrNull()?.conversationMemberCount
        lastSpokenSenderKey = null
        currentIndex =
            if (chunks.isEmpty()) {
                0
            } else {
                firstChunkIndexForSentence(startSentenceIndex.coerceAtLeast(0))
            }
        progress.reset()
        pendingResumeAnnouncement = null
        messageIndexAtPause = null
        if (chunks.isEmpty()) {
            announceSenderForCurrentMessage = false
            senderAnnouncedAtMessageIndex = null
            _state.value = TtsState.Idle(sessionId = playbackSessionId)
            return
        }
        val messageIndex = projection.messageIndexForChunk(currentIndex)
        announceSenderForCurrentMessage = currentIndex != projection.firstChunkIndexOfMessage(messageIndex)
        senderAnnouncedAtMessageIndex = null
        enqueueFromCurrentIndex()
    }

    /**
     * Extends an active queue with more messages (auto-read live continuation).
     * No-op when idle or errored — appending must never resurrect a finished
     * session. While speaking, appended chunks top up the bounded lookahead
     * window only as needed; while paused, resume() re-enqueues from [currentIndex].
     */
    fun append(moreMessages: List<TtsQueuedMessage>): Boolean {
        val current = _state.value
        val speaking =
            when (current) {
                is TtsState.Speaking -> current
                is TtsState.Preparing -> current.retained as? TtsState.Speaking
                else -> null
            }
        val active = speaking != null || current is TtsState.Paused
        // A live echo can race a history load that already queued the same
        // message — identity wins over arrival order.
        val queuedIds = messages.mapNotNullTo(hashSetOf()) { it.messageIdHex.takeIf(String::isNotEmpty) }
        val newMessages =
            if (active) {
                moreMessages.filter { it.messageIdHex.isEmpty() || queuedIds.add(it.messageIdHex) }
            } else {
                emptyList()
            }
        if (newMessages.isEmpty()) return false
        applyResolvedMemberCount(newMessages.asReversed().firstNotNullOfOrNull { it.conversationMemberCount })
        val firstAppendedIndex = appendMessages(newMessages)
        if (speaking != null) {
            // A parked terminal chunk has already been spoken, so progress has
            // to move onto the appended run instead of waiting on a callback
            // that will never come again.
            if (parkedTerminalGeneration == generation) {
                parkedTerminalGeneration = null
                currentIndex = firstAppendedIndex
                nextEnqueueIndex = firstAppendedIndex
            }
            publishSpeaking(currentIndex)
            topUpEnqueuedChunks()
        } else {
            val paused = current as? TtsState.Paused
            val preservedPassage =
                if (paused?.error != null) {
                    paused.passage
                } else {
                    rangeTracker.fallbackPassage(chunks[currentIndex])
                }
            publishPaused(currentIndex, passage = preservedPassage)
        }
        return true
    }

    fun failBeforePlayback(
        error: TtsError,
        chunkCount: Int,
        messageCount: Int = 0,
        messagePreview: String = "",
    ) {
        clearTerminalQueue(finalChunkIndex = 0, stopEngineNow = true)
        val meta = TtsQueueSessionMeta(playbackSessionId, messageProgressGeneration)
        _state.value = buildBeforePlaybackErrorState(error, meta, chunkCount, messageCount, messagePreview)
        onTerminal()
    }

    fun pause() {
        val speaking = _state.value as? TtsState.Speaking ?: return
        pauseAt(speaking.chunkIndex)
    }

    /**
     * Pauses a session parked behind a pending target seek. The parked terminal was already spoken,
     * so the cursor stays on it; the pending edge request no longer owns where playback goes.
     */
    fun pauseParked() {
        val parked = _state.value as? TtsState.Preparing ?: return
        if (parked.retained !is TtsState.Speaking) return
        edgeRequestGeneration = null
        targetSeekGeneration = null
        parkedTerminalGeneration = null
        pauseAt(currentIndex)
    }

    /** Freezes playback at [chunkIndex] after invalidating callbacks from the stopped engine queue. */
    private fun pauseAt(
        chunkIndex: Int,
        error: TtsError? = null,
        stopEngineNow: Boolean = true,
    ) {
        val frozenPassage =
            when (val current = _state.value) {
                is TtsState.Speaking -> current.passage
                is TtsState.Preparing -> (current.retained as? TtsState.Speaking)?.passage
                else -> null
            }
        playbackCallbacks.advance()
        if (stopEngineNow) stopEngine()
        progress.clearSpokenPayloads()
        rangeTracker.clear()
        bufferedCompletions.clear()
        refreshAtNextBoundary = false
        currentIndex = chunkIndex
        nextEnqueueIndex = 0
        pendingResumeAnnouncement = null
        messageIndexAtPause = projection.messageIndexForChunk(currentIndex)
        publishPaused(currentIndex, frozenPassage, error = error)
    }

    /** Records a recoverable error on a paused queue while preserving cursor and highlight passage. */
    fun reportPausedError(error: TtsError) {
        val paused = _state.value as? TtsState.Paused ?: return
        _state.value = paused.copy(error = error)
    }

    fun resume() {
        val paused = _state.value as? TtsState.Paused ?: return
        currentIndex = paused.chunkIndex
        // Demote Announce to Suppress when resuming the message already interrupted by pause().
        val backAtPausedMessage = projection.messageIndexForChunk(currentIndex) == messageIndexAtPause
        val announcement =
            if (pendingResumeAnnouncement == SenderAnnouncement.Announce && backAtPausedMessage) {
                SenderAnnouncement.Suppress
            } else {
                pendingResumeAnnouncement
            }
        when (announcement) {
            SenderAnnouncement.Announce -> {
                announceSenderForCurrentMessage = true
                senderAnnouncedAtMessageIndex = null
            }

            SenderAnnouncement.Suppress -> {
                announceSenderForCurrentMessage = false
                senderAnnouncedAtMessageIndex = projection.messageIndexForChunk(currentIndex)
            }

            // Recompute sender narration when resuming at a message's first chunk.
            else -> {
                announceSenderForCurrentMessage = false
                senderAnnouncedAtMessageIndex = null
            }
        }
        pendingResumeAnnouncement = null
        enqueueFromCurrentIndex()
    }

    /** Clears the queue and makes every outstanding platform callback stale. */
    fun stop() {
        playbackCallbacks.advance()
        stopEngine()
        rangeTracker.clear()
        bufferedCompletions.clear()
        messages = emptyList()
        conversationMemberCount = null
        lastSpokenSenderKey = null
        projection = TtsQueueProjection.EMPTY
        currentIndex = 0
        nextEnqueueIndex = 0
        progress.reset()
        announceSenderForCurrentMessage = false
        senderAnnouncedAtMessageIndex = null
        pendingResumeAnnouncement = null
        messageIndexAtPause = null
        _state.value = TtsState.Idle(sessionId = playbackSessionId)
    }

    fun skipNextMessage(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!isNavigable()) return TtsNavigationOutcome.Inactive
        val nextMessage = projection.messageIndexForChunk(currentIndex) + 1
        return when {
            nextMessage >= messages.size && deferAtEdge -> deferToEdge(TtsNavigationOutcome.AtNewerEdge)
            nextMessage >= messages.size -> {
                completeThroughNavigation()
                TtsNavigationOutcome.Completed
            }

            else -> {
                moveTo(projection.firstChunkIndexOfMessage(nextMessage), SenderAnnouncement.Announce)
                TtsNavigationOutcome.Moved
            }
        }
    }

    fun skipPreviousMessage(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!isNavigable()) return TtsNavigationOutcome.Inactive
        val currentMessage = projection.messageIndexForChunk(currentIndex)
        return if (currentMessage == 0 && deferAtEdge) {
            deferToEdge(TtsNavigationOutcome.AtOlderEdge)
        } else {
            val target = projection.firstChunkIndexOfMessage((currentMessage - 1).coerceAtLeast(0))
            moveTo(target, announcementForTarget(target))
            TtsNavigationOutcome.Moved
        }
    }

    fun skipNextSentence(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!isNavigable()) return TtsNavigationOutcome.Inactive
        val target = projection.firstChunkIndexAfterSentenceContaining(currentIndex)
        return when {
            target >= chunks.size && deferAtEdge -> deferToEdge(TtsNavigationOutcome.AtNewerEdge)
            target >= chunks.size -> {
                completeThroughNavigation()
                TtsNavigationOutcome.Completed
            }

            else -> {
                moveTo(target, announcementForTarget(target))
                TtsNavigationOutcome.Moved
            }
        }
    }

    fun skipPreviousSentence(deferAtEdge: Boolean = false): TtsNavigationOutcome {
        if (!isNavigable()) return TtsNavigationOutcome.Inactive
        // Only the very first chunk is a genuine boundary crossing — anywhere
        // later in the first sentence, "previous" restarts that sentence.
        return if (currentIndex == 0 && deferAtEdge) {
            deferToEdge(TtsNavigationOutcome.AtOlderEdge)
        } else {
            val currentSentenceStart = projection.firstChunkIndexOfSentenceContaining(currentIndex)
            val target =
                if (currentSentenceStart == 0) {
                    0
                } else {
                    projection.firstChunkIndexOfSentenceContaining(currentSentenceStart - 1)
                }
            moveTo(target, announcementForTarget(target))
            TtsNavigationOutcome.Moved
        }
    }

    /**
     * Repositions to the first chunk of [sentenceIndex] in [messageIdHex].
     * Unlike ordinary previous/next navigation, seeking to the current
     * sentence is an explicit replay request and therefore always requeues it.
     */
    @Suppress("ReturnCount") // Each result preserves the exact reason a requested seek could not move.
    fun seekTo(
        messageIdHex: String,
        sentenceIndex: Int,
    ): TtsSeekResult {
        if (!isNavigable()) return TtsSeekResult.SessionInactive
        val targetMessage = messages.indexOfFirst { it.messageIdHex == messageIdHex }
        if (targetMessage < 0) return TtsSeekResult.MessageNotInWindow
        if (sentenceIndex !in 0 until messageSentenceCount[targetMessage]) {
            return TtsSeekResult.SentenceOutOfRange
        }
        val target =
            projection.firstChunkIndexOfSentence(targetMessage, sentenceIndex)
                ?: return TtsSeekResult.SentenceOutOfRange
        // An explicit seek supersedes any in-flight history-edge request. Its
        // eventual settlement must not move the freshly chosen cursor.
        edgeRequestGeneration = null
        targetSeekGeneration = null
        parkedTerminalGeneration = null
        val crossedMessage = projection.messageIndexForChunk(currentIndex) != targetMessage
        val announcement = if (crossedMessage) SenderAnnouncement.Announce else SenderAnnouncement.Suppress
        if (_state.value is TtsState.Paused) {
            currentIndex = target
            pendingResumeAnnouncement = announcement
            publishPaused(target, error = null)
        } else {
            requeueFrom(target, announcement)
        }
        return if (crossedMessage) {
            TtsSeekResult.RepositionedAcrossMessages
        } else {
            TtsSeekResult.Repositioned
        }
    }

    /**
     * Replaces the queued message window while a session is active, landing on
     * [targetMessageIdHex]. Bookkeeping is re-derived from message identity
     * because positions are not stable across prepends or eviction. While
     * speaking the engine restarts at the target — while paused only the
     * cursor moves, exactly like a paused navigation tap. [resolvedMemberCount]
     * comes from the fresh request, independently of retained message order.
     */
    fun replaceWindow(
        window: List<TtsQueuedMessage>,
        targetMessageIdHex: String,
        targetSentence: TtsWindowSentenceTarget,
        sentenceOrdinal: Int? = null,
        resolvedMemberCount: Int? = null,
    ): Boolean {
        // An empty target would alias every ad-hoc message in the window.
        require(targetMessageIdHex.isNotEmpty()) { "window replacement needs a concrete target id" }
        val current = _state.value
        val active = current is TtsState.Speaking || current is TtsState.Paused || current is TtsState.Preparing
        val targetMessage = window.indexOfFirst { it.messageIdHex == targetMessageIdHex }
        val validTarget =
            targetMessage >= 0 &&
                (sentenceOrdinal == null || window[targetMessage].chunks.any { it.sentenceIndex == sentenceOrdinal })
        if (!active || !validTarget) return false
        messageProgressGeneration += 1
        val currentMessageId = messageIdAt(projection.messageIndexForChunk(currentIndex))
        val announcedId = senderAnnouncedAtMessageIndex?.let(::messageIdAt)
        val pausedId = messageIndexAtPause?.let(::messageIdAt)
        applyResolvedMemberCount(resolvedMemberCount)
        bufferedCompletions.clear()
        messages = window
        projection = TtsQueueProjection.from(messages)
        senderAnnouncedAtMessageIndex = announcedId?.let(::messageIndexOf)
        messageIndexAtPause = pausedId?.let(::messageIndexOf)
        val targetChunk =
            if (sentenceOrdinal == null) {
                targetChunkFor(targetMessage, targetSentence)
            } else {
                chunks.indices.first {
                    projection.messageIndexForChunk(it) == targetMessage &&
                        chunks[it].sentenceIndex == sentenceOrdinal
                }
            }
        val announcement =
            if (targetMessageIdHex == currentMessageId) SenderAnnouncement.Suppress else SenderAnnouncement.Announce
        if (current is TtsState.Paused) {
            currentIndex = targetChunk
            pendingResumeAnnouncement =
                when {
                    announcement == SenderAnnouncement.Announce -> SenderAnnouncement.Announce
                    pendingResumeAnnouncement == SenderAnnouncement.Announce -> SenderAnnouncement.Announce
                    else -> SenderAnnouncement.Suppress
                }
            publishPaused(targetChunk, error = null)
        } else {
            requeueFrom(targetChunk, announcement)
        }
        return true
    }

    fun queuedMessagesSnapshot(): List<TtsQueuedMessage> = messages

    private fun firstChunkIndexForSentence(sentenceIndex: Int): Int {
        val lastChunk =
            if (messages.size == 1) {
                chunks.lastIndex
            } else {
                projection.firstChunkIndexOfMessage(1) - 1
            }
        return (0..lastChunk).firstOrNull { chunks[it].sentenceIndex == sentenceIndex } ?: 0
    }

    private fun targetChunkFor(
        messageIndex: Int,
        targetSentence: TtsWindowSentenceTarget,
    ): Int {
        val firstChunk = projection.firstChunkIndexOfMessage(messageIndex)
        if (targetSentence == TtsWindowSentenceTarget.First) return firstChunk
        val lastChunk =
            if (messageIndex == messages.lastIndex) {
                chunks.lastIndex
            } else {
                projection.firstChunkIndexOfMessage(messageIndex + 1) - 1
            }
        return projection.firstChunkIndexOfSentenceContaining(lastChunk)
    }

    private fun messageIdAt(index: Int): String? = messages.getOrNull(index)?.messageIdHex?.takeIf(String::isNotEmpty)

    private fun messageIndexOf(id: String): Int? = messages.indexOfFirst { it.messageIdHex == id }.takeIf { it >= 0 }

    /**
     * Applies the verdict of the edge request armed by a deferred navigation.
     * A caller that already repositioned playback advanced the generation,
     * which makes this call inert.
     *
     * The end-of-history verdicts act whether or not a terminal chunk parked:
     * the tap has to mean the same thing either way, and only this side knows
     * where the cursor ended up. [TtsEdgeSettlement.Retained] instead pauses a
     * parked terminal — it was already spoken, so keeping the session Speaking
     * would hold audio focus in silence with nothing left to play.
     */
    fun settleEdgeRequest(settlement: TtsEdgeSettlement) {
        if (edgeRequestGeneration != generation) return
        val parked = parkedTerminalGeneration == generation
        edgeRequestGeneration = null
        targetSeekGeneration = null
        parkedTerminalGeneration = null
        when (settlement) {
            TtsEdgeSettlement.RestartedWindow -> moveTo(0, announcementForTarget(0))
            TtsEdgeSettlement.CompletedSession -> completeThroughNavigation()
            TtsEdgeSettlement.Retained -> if (parked) pauseAt(currentIndex)
            TtsEdgeSettlement.Resolved -> if (parked) finishPlayback()
        }
    }

    /**
     * The exact engine payload of the utterance the queue is currently
     * speaking, or null when [utteranceId] is stale, out of generation, or not
     * the active chunk. An utterance that fails this validation cannot update
     * native word position or contribute a calibration sample.
     */
    fun submittedChunk(utteranceId: String?): TtsChunk? {
        val index = parseCurrentGenerationIndex(utteranceId) ?: return null
        val active = _state.value is TtsState.Speaking && index == currentIndex
        return if (active) rangeTracker.submitted(index) else null
    }

    /** Returns a pre-buffered successor chunk submitted in the active generation (for early `onStart`). */
    fun bufferedSubmittedChunk(utteranceId: String?): TtsChunk? {
        val index = parseCurrentGenerationIndex(utteranceId) ?: return null
        val future = _state.value is TtsState.Speaking && index in (currentIndex + 1) until nextEnqueueIndex
        return if (future) rangeTracker.submitted(index) else null
    }

    /** Returns the chunk index if [utteranceId] belongs to an unretired submitted chunk in the active generation. */
    fun submittedIndexInCurrentGeneration(utteranceId: String?): Int? {
        val index = parseCurrentGenerationIndex(utteranceId) ?: return null
        val activeWindow = _state.value is TtsState.Speaking && parkedTerminalGeneration != generation
        val unretired = index in currentIndex until nextEnqueueIndex && rangeTracker.submitted(index) != null
        return if (activeWindow && unretired) index else null
    }

    /** Returns the submitted spoken text length (including any sender announcement) for chunk [index], if present. */
    fun chunkTextLength(index: Int): Int? {
        val submitted = rangeTracker.submitted(index)
        return submitted?.text?.length ?: chunks.getOrNull(index)?.text?.length
    }

    /** Records audible identity only after a current engine callback and tops up lookahead chunks. */
    fun onStarted(utteranceId: String?) {
        val index = parseCurrentGenerationIndex(utteranceId) ?: return
        if (_state.value !is TtsState.Speaking || index != currentIndex) return
        recordSpokenSender(index)
        topUpEnqueuedChunks()
    }

    /** Retains the last message speaker while document narration remains body-first. */
    private fun recordSpokenSender(index: Int) {
        val message = messages[projection.messageIndexForChunk(index)]
        if (message.attachmentDisplayName == null) lastSpokenSenderKey = message.senderKey
    }

    /**
     * Advances playback in submission order. Future buffered completions are recorded without
     * skipping [currentIndex] and drained in order when their predecessors finish.
     */
    fun onDone(utteranceId: String?): TtsDoneOutcome {
        val completedIndex = parseCurrentGenerationIndex(utteranceId) ?: return TtsDoneOutcome.Ignored
        val valid = _state.value is TtsState.Speaking && completedIndex in currentIndex until nextEnqueueIndex
        return when {
            !valid -> TtsDoneOutcome.Ignored
            completedIndex > currentIndex ->
                if (bufferedCompletions.add(completedIndex)) TtsDoneOutcome.Buffered else TtsDoneOutcome.Ignored
            else -> drainCompletedFromCurrent()
        }
    }

    private fun drainCompletedFromCurrent(): TtsDoneOutcome {
        val rangeStart = currentIndex
        var lastCompleted = currentIndex
        while (bufferedCompletions.remove(lastCompleted + 1)) lastCompleted += 1
        for (idx in rangeStart..lastCompleted) {
            recordSpokenSender(idx)
            rangeTracker.remove(idx)
        }
        val completedRange = rangeStart..lastCompleted
        val completedMessage = projection.messageIndexForChunk(lastCompleted)
        val next = lastCompleted + 1
        return when {
            next < chunks.size -> {
                val sameMessage =
                    completedMessage == projection.messageIndexForChunk(rangeStart) &&
                        projection.messageIndexForChunk(next) == completedMessage
                if (sameMessage) progress.advanceWithinMessage(progressAtChunkEnd(lastCompleted))
                advanceToChunk(next)
                TtsDoneOutcome.Advanced(next, completedRange)
            }
            edgeRequestGeneration == generation -> {
                if (lastCompleted != rangeStart) {
                    currentIndex = lastCompleted
                    publishSpeaking(lastCompleted)
                }
                parkedTerminalGeneration = generation
                if (targetSeekGeneration == generation) {
                    (_state.value as? TtsState.Speaking)?.let { _state.value = TtsState.Preparing(it) }
                }
                TtsDoneOutcome.Parked(completedRange)
            }
            else -> {
                finishPlayback()
                TtsDoneOutcome.Completed(completedRange)
            }
        }
    }

    private fun advanceToChunk(next: Int) {
        currentIndex = next
        announceSenderForCurrentMessage = false
        publishSpeaking(currentIndex)
        if (refreshAtNextBoundary) {
            refreshAtNextBoundary = false
            requeueFrom(next, SenderAnnouncement.Natural, preservePendingSeek = true)
        } else {
            topUpEnqueuedChunks()
        }
    }

    fun onError(
        utteranceId: String?,
        errorCode: Int,
    ) {
        val failedIndex = parseCurrentGenerationIndex(utteranceId) ?: return
        val activeState = _state.value as? TtsState.Speaking
        if (activeState == null || failedIndex < currentIndex) return
        val error =
            when (errorCode) {
                TextToSpeech.ERROR_NETWORK,
                TextToSpeech.ERROR_NETWORK_TIMEOUT,
                -> TtsError.Network

                else -> TtsError.Synthesis
            }
        // A prebuffered later utterance can fail before earlier speech finishes.
        // Retain the earliest unfinished sentence and its frozen passage, rather than skipping ahead.
        pauseAt(currentIndex, error)
        onInterrupted()
    }

    /**
     * Framework stop callbacks never imply completion. Queue-owned stop paths advance
     * [generation] before stopping the engine, so an active callback means the engine stopped
     * unexpectedly: pause with a recoverable error so playback is never stranded in Speaking.
     */
    fun onStopped(
        utteranceId: String?,
        @Suppress("UNUSED_PARAMETER") interrupted: Boolean,
    ) {
        val stoppedIndex = parseCurrentGenerationIndex(utteranceId) ?: return
        if (_state.value !is TtsState.Speaking || stoppedIndex < currentIndex) return
        pauseAt(currentIndex, TtsError.Synthesis)
        onInterrupted()
    }

    /** Returns whether [stalledGeneration]/[stalledChunkIndex] still targets the active speaking chunk. */
    fun canStall(
        stalledGeneration: Long,
        stalledChunkIndex: Int,
    ): Boolean =
        _state.value is TtsState.Speaking &&
            stalledGeneration == generation &&
            stalledChunkIndex == currentIndex

    /** Transitions a confirmed stalled utterance to recoverable pause without blocking on engine stop. */
    fun onStalled(
        stalledGeneration: Long,
        stalledChunkIndex: Int,
    ): Boolean {
        if (!canStall(stalledGeneration, stalledChunkIndex)) return false
        pauseAt(currentIndex, TtsError.Synthesis, stopEngineNow = false)
        onInterrupted()
        return true
    }

    enum class RangeApplication {
        Stale,
        FallbackOnly,
        VisibleWord,
    }

    /** Publishes range progress only for the active generation and chunk. */
    @Suppress("ReturnCount")
    fun onRangeStart(
        utteranceId: String?,
        start: Int,
        end: Int,
        @Suppress("UNUSED_PARAMETER") frame: Int = 0,
    ): RangeApplication {
        val callbackIndex = parseCurrentGenerationIndex(utteranceId) ?: return RangeApplication.Stale
        val speaking = _state.value as? TtsState.Speaking ?: return RangeApplication.Stale
        val unretired = parkedTerminalGeneration != generation && rangeTracker.submitted(callbackIndex) != null
        if (callbackIndex != currentIndex || !unretired) return RangeApplication.Stale
        val chunk = chunks[callbackIndex]
        val passage = rangeTracker.passageForRange(chunk, start, end)
        val messageIndex = projection.messageIndexForChunk(callbackIndex)
        progress.applyRangeStart(
            chunkIndex = callbackIndex,
            start = start,
            end = end,
            messageOffsetBeforeChunk = projection.chunkOffsetInMessage(callbackIndex),
            messageSpeakableLength = projection.messageSpeakableLength(messageIndex),
            sentenceFallback = sentenceFallbackProgress(callbackIndex),
        )
        _state.value =
            speaking.copy(
                messageProgressFraction = progress.fraction,
                passage = passage,
            )
        return if (passage?.visibleWord?.isNotEmpty() == true) {
            RangeApplication.VisibleWord
        } else {
            RangeApplication.FallbackOnly
        }
    }

    private fun isNavigable(): Boolean {
        val current = _state.value
        return current is TtsState.Speaking || current is TtsState.Paused || current is TtsState.Preparing
    }

    fun deferForTargetSeek(): Boolean {
        if (!isNavigable()) return false
        edgeRequestGeneration = generation
        targetSeekGeneration = generation
        return true
    }

    /** Arms the edge deferral for the request the caller is about to start. */
    private fun deferToEdge(outcome: TtsNavigationOutcome): TtsNavigationOutcome {
        targetSeekGeneration = null
        edgeRequestGeneration = generation
        return outcome
    }

    private fun announcementForTarget(target: Int): SenderAnnouncement =
        if (projection.messageIndexForChunk(target) != projection.messageIndexForChunk(currentIndex)) {
            SenderAnnouncement.Announce
        } else {
            SenderAnnouncement.Suppress
        }

    /**
     * Repositions playback. While speaking the engine queue restarts at the
     * target immediately. While paused only the position and progress move —
     * no chunk is enqueued and the target's announcement decision is held
     * until resume(). An Announce earned by crossing a message boundary
     * survives later same-message repositions: that message's sender has
     * still never been spoken.
     */
    private fun moveTo(
        index: Int,
        announcement: SenderAnnouncement,
    ) {
        if (_state.value is TtsState.Paused) {
            // A tap that does not move the position must not disturb the
            // pending resume announcement.
            if (index == currentIndex) return
            currentIndex = index
            pendingResumeAnnouncement =
                when {
                    announcement == SenderAnnouncement.Announce -> SenderAnnouncement.Announce
                    pendingResumeAnnouncement == SenderAnnouncement.Announce -> SenderAnnouncement.Announce
                    else -> SenderAnnouncement.Suppress
                }
            publishPaused(index, error = null)
        } else {
            requeueFrom(index, announcement)
        }
    }

    /** Stops the engine before publishing terminal completion caused by user navigation. */
    private fun completeThroughNavigation() {
        playbackCallbacks.advance()
        stopEngine()
        finishPlayback()
    }

    /** Publishes terminal idle state after invalidating callbacks from the completed queue. */
    private fun finishPlayback() {
        val completedCount = chunks.size
        val meta = TtsQueueSessionMeta(playbackSessionId, messageProgressGeneration)
        val completedState =
            buildCompletedIdleState(
                meta = meta,
                chunkCount = completedCount,
                messageCount = messages.size,
                lastSentenceCount = messageSentenceCount.lastOrNull() ?: 0,
                lastPreview = messages.lastOrNull()?.preview.orEmpty(),
            )
        clearTerminalQueue(completedCount)
        _state.value = completedState
        onTerminal()
    }

    private fun clearTerminalQueue(
        finalChunkIndex: Int,
        stopEngineNow: Boolean = false,
    ) {
        playbackCallbacks.advance()
        if (stopEngineNow) stopEngine()
        rangeTracker.clear()
        bufferedCompletions.clear()
        messages = emptyList()
        projection = TtsQueueProjection.EMPTY
        currentIndex = finalChunkIndex
        nextEnqueueIndex = 0
        progress.reset()
        announceSenderForCurrentMessage = false
        pendingResumeAnnouncement = null
        messageIndexAtPause = null
    }

    /** Replaces pending engine utterances from [index] under a new callback token. */
    private fun requeueFrom(
        index: Int,
        announcement: SenderAnnouncement,
        preservePendingSeek: Boolean = false,
    ) {
        val previousGeneration = generation
        val hadEdgeRequest = preservePendingSeek && edgeRequestGeneration == previousGeneration
        val hadTargetSeek = preservePendingSeek && targetSeekGeneration == previousGeneration
        playbackCallbacks.advance()
        if (hadEdgeRequest) edgeRequestGeneration = generation
        if (hadTargetSeek) targetSeekGeneration = generation
        stopEngine()
        progress.clearSpokenPayloads()
        rangeTracker.clear()
        bufferedCompletions.clear()
        refreshAtNextBoundary = false
        currentIndex = index
        announceSenderForCurrentMessage = announcement == SenderAnnouncement.Announce
        senderAnnouncedAtMessageIndex =
            if (announcement == SenderAnnouncement.Suppress) projection.messageIndexForChunk(index) else null
        enqueueFromCurrentIndex()
    }

    /** Submits the bounded lookahead window from [currentIndex] under the current callback generation. */
    private fun enqueueFromCurrentIndex() {
        if (chunks.isEmpty()) {
            _state.value = TtsState.Idle(sessionId = playbackSessionId)
            return
        }
        nextEnqueueIndex = currentIndex
        publishSpeaking(currentIndex)
        topUpEnqueuedChunks()
    }

    /** Submits chunks up to `[currentIndex, currentIndex + TTS_ENQUEUE_LOOKAHEAD_CHUNKS)` in one rate batch. */
    private fun topUpEnqueuedChunks() {
        val targetEnd = minOf(chunks.size, currentIndex + TTS_ENQUEUE_LOOKAHEAD_CHUNKS)
        if (nextEnqueueIndex >= targetEnd) return
        val activeGeneration = generation
        onEnqueueBatch {
            while (nextEnqueueIndex < targetEnd &&
                generation == activeGeneration &&
                _state.value is TtsState.Speaking
            ) {
                val chunk = chunks[nextEnqueueIndex]
                nextEnqueueIndex += 1
                val utteranceId = formatTtsUtteranceId(activeGeneration, chunk.index)
                val result = enqueueSubmitted(chunk, utteranceId)
                if (result != TextToSpeech.SUCCESS) {
                    onError(utteranceId, result)
                    break
                }
                announceSenderForCurrentMessage = false
            }
        }
    }

    private fun enqueueSubmitted(
        chunk: TtsChunk,
        utteranceId: String,
    ): Int {
        val submitted = spokenChunk(chunk)
        progress.recordEnqueue(
            chunkIndex = chunk.index,
            spokenTextLength = submitted.text.length,
            chunkTextLength = chunk.text.length,
        )
        rangeTracker.record(submitted)
        return enqueue(submitted, utteranceId)
    }

    private fun spokenChunk(chunk: TtsChunk): TtsChunk {
        if (chunk.senderPrefix != null) return chunk
        val messageIndex = projection.messageIndexForChunk(chunk.index)
        val message = messages[messageIndex]
        return if (message.announcementsPrepared) chunk else announceChunk(chunk, messageIndex, message)
    }

    private fun announceChunk(
        chunk: TtsChunk,
        messageIndex: Int,
        message: TtsQueuedMessage,
    ): TtsChunk {
        val isFirstChunkOfMessage = chunk.index == projection.firstChunkIndexOfMessage(messageIndex)
        // A cross-message sentence skip can target a mid-message sentence, so
        // a forced announcement attaches to the target chunk itself.
        val forcedAtTarget = announceSenderForCurrentMessage && chunk.index == currentIndex
        val introduceSpeaker =
            if (conversationMemberCount == 2) {
                (isFirstChunkOfMessage || chunk.index == currentIndex) &&
                    changedTwoMemberSpeaker(messageIndex, chunk.index)
            } else {
                forcedAtTarget || (isFirstChunkOfMessage && shouldAnnounceSender(messageIndex))
            }
        val announced =
            message.attachmentDisplayName == null && introduceSpeaker && message.senderDisplayName.isNotBlank()
        if (!announced) return if (chunk.senderPrefix == null) chunk else chunk.copy(senderPrefix = null)
        senderAnnouncedAtMessageIndex = messageIndex
        return prependTtsSenderPrefix(chunk, message.senderDisplayName)
    }

    /** Uses the audible session at a requeue target and queued predecessors only for future messages. */
    private fun changedTwoMemberSpeaker(
        messageIndex: Int,
        chunkIndex: Int,
    ): Boolean {
        val previousSender =
            if (chunkIndex == currentIndex) {
                lastSpokenSenderKey
            } else {
                messages.take(messageIndex).lastOrNull { it.attachmentDisplayName == null }?.senderKey
                    ?: lastSpokenSenderKey
            }
        return previousSender != null && !messages[messageIndex].senderKey.equals(previousSender, ignoreCase = true)
    }

    /** Unknown background projections retain the last resolved roster context of this speech session. */
    private fun applyResolvedMemberCount(count: Int?) {
        if (count != null) conversationMemberCount = count
    }

    private fun shouldAnnounceSender(messageIndex: Int): Boolean =
        when {
            announceSenderForCurrentMessage -> true
            senderAnnouncedAtMessageIndex == messageIndex -> false
            messageIndex == 0 -> true
            messages[messageIndex - 1].attachmentDisplayName != null -> true
            else ->
                !messages[messageIndex].senderKey.equals(messages[messageIndex - 1].senderKey, ignoreCase = true)
        }

    private fun replaceMessages(newMessages: List<TtsQueuedMessage>) {
        rangeTracker.clear()
        messages = newMessages
        projection = TtsQueueProjection.from(messages)
    }

    private fun appendMessages(moreMessages: List<TtsQueuedMessage>): Int {
        val firstAppendedChunkIndex = chunks.size
        messages = messages + moreMessages
        projection = projection.append(moreMessages)
        return firstAppendedChunkIndex
    }

    private fun sentenceFallbackProgress(chunkIndex: Int): Float =
        TtsMessageProgress.sentenceFallback(
            chunks[chunkIndex].sentenceIndex,
            messageSentenceCount[projection.messageIndexForChunk(chunkIndex)],
        )

    private fun progressAtChunkEnd(chunkIndex: Int): Float =
        TtsMessageProgress.chunkEndProgress(
            projection.chunkOffsetInMessage(chunkIndex),
            chunks[chunkIndex].text.length,
            projection.messageSpeakableLength(projection.messageIndexForChunk(chunkIndex)),
        )

    private fun syncedPosition(chunkIndex: Int): TtsQueuePositionState {
        val messageIndex = projection.messageIndexForChunk(chunkIndex)
        progress.syncBaseline(
            message = messages[messageIndex],
            chunkIndex = chunkIndex,
            messageIndex = messageIndex,
            sentenceFallback = sentenceFallbackProgress(chunkIndex),
        )
        return TtsQueuePositionState(
            sessionId = playbackSessionId,
            chunkIndex = chunkIndex,
            chunkCount = chunks.size,
            messageIndex = messageIndex,
            messageCount = messages.size,
            sentenceIndex = chunks[chunkIndex].sentenceIndex,
            sentenceCount = messageSentenceCount[messageIndex],
            messagePreview = messages[messageIndex].preview,
            messageProgressFraction = progress.fraction,
            messageProgressGeneration = messageProgressGeneration,
        )
    }

    private fun publishSpeaking(chunkIndex: Int) {
        val passage = rangeTracker.fallbackPassage(chunks[chunkIndex])
        _state.value = buildSpeakingTtsState(syncedPosition(chunkIndex), passage)
    }

    private fun publishPaused(
        chunkIndex: Int,
        passage: TtsPassage? = rangeTracker.fallbackPassage(chunks[chunkIndex]),
        error: TtsError? = (_state.value as? TtsState.Paused)?.error,
    ) {
        _state.value = buildPausedTtsState(error, syncedPosition(chunkIndex), passage)
    }

    private fun parseCurrentGenerationIndex(id: String?): Int? = parseTtsUtteranceIndex(id, generation, chunks.size)

    internal companion object {
        /** Maximum chunks pre-submitted to the engine ahead of [currentIndex] to eliminate gaps without rate storms. */
        const val TTS_ENQUEUE_LOOKAHEAD_CHUNKS = 3
    }
}
