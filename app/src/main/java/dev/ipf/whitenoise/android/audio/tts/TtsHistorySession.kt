package dev.ipf.whitenoise.android.audio.tts

import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.AppMessageRecordFfi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Transport-visible progress of a pending read-aloud history edge request. */
sealed interface TtsHistoryEdgeState {
    val direction: TtsHistoryDirection

    data class Loading(
        override val direction: TtsHistoryDirection,
    ) : TtsHistoryEdgeState

    data class Failed(
        override val direction: TtsHistoryDirection,
    ) : TtsHistoryEdgeState
}

/** Stable protocol-free owner for one conversation-backed playback session. */
internal data class TtsConversationSource(
    val accountRef: String,
    val groupIdHex: String,
    val sessionId: Long,
)

/**
 * Canonical-timeline paging surface a read-aloud session drives. Backed by the
 * conversation's live subscription window — never by an Android-side cache.
 */
internal interface TtsHistoryPager {
    val hasMoreBefore: Boolean
    val hasMoreAfter: Boolean

    fun timelineRecords(): List<AppMessageRecordFfi>

    suspend fun loadOlder(): Boolean

    suspend fun loadNewer(): Boolean

    suspend fun ensureLoaded(
        messageIdHex: String,
        timelineAt: ULong,
    ): Boolean

    suspend fun projectSpeakable(record: AppMessageRecordFfi): TtsSpeakableEntry?

    /** True while [entry] still matches the live conversation row's body, deletion, and invalidation state. */
    fun isEntryCurrent(entry: TtsSpeakableEntry): Boolean {
        val id = entry.messageIdHex
        if (id.isEmpty()) return true
        val live = timelineRecords().firstOrNull { it.messageIdHex == id }
        val expected = entry.sourceText
        return live != null &&
            !live.invalidated &&
            (expected == null || resolveTtsSpeakableSource(live, editedText = null)?.text == expected)
    }
}

/**
 * Routes transport navigation for the active read-aloud queue and, for
 * conversation-backed sessions, resolves edge hits by paging the canonical
 * timeline instead of letting the queue complete early. All entry points run
 * on the main thread — page loads run in [scope] guarded by a generation that
 * every invalidation (stop, replacement, conversation switch) advances.
 */
class TtsHistorySession internal constructor(
    internal val controller: TtsController,
    private val scope: CoroutineScope,
    private val resolvePager: (accountRef: String?, groupIdHex: String) -> TtsHistoryPager?,
    private val preparationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val _edgeState = MutableStateFlow<TtsHistoryEdgeState?>(null)
    val edgeState: StateFlow<TtsHistoryEdgeState?> = _edgeState.asStateFlow()

    private val mutableConversationSource = MutableStateFlow<TtsConversationSource?>(null)
    internal val conversationSource: StateFlow<TtsConversationSource?> = mutableConversationSource.asStateFlow()

    private var conversation: TtsConversationSource? = null
    private val pending = TtsHistoryPendingRequest { _edgeState.value = null }
    internal var liveTailAttached = true
    internal var lastKnownTimelineTailId: String? = null

    // The live conversation tail as last verified against the timeline. A
    // genuine arrival keeps this id in the loaded window, a window trim drops
    // it — that asymmetry is what tells the two apart at append time.
    internal val liveAppendDeferred: Boolean
        get() = pending.playbackDeferral && !pending.renderedSeek

    /** Optional barrier used by concurrency tests at the guarded settlement boundary. */
    @VisibleForTesting
    internal var settlementAwaiterForTests: (() -> Unit)? = null

    init {
        scope.launch {
            controller.state.collect { state ->
                val terminal = state is TtsState.Idle || state is TtsState.Error
                if (terminal && conversation != null) onSessionCleared()
            }
        }
    }

    /** Registers the conversation whose canonical timeline backs the new queue. */
    fun onConversationSessionStarted(
        accountRef: String?,
        groupIdHex: String,
        capturedLiveTailId: String? = null,
    ) {
        val sourceAccount = accountRef?.takeIf { it.isNotBlank() }
        val sourceGroup = groupIdHex.takeIf { it.isNotBlank() }
        val sessionId = controller.state.value.sessionId
        if (sourceAccount == null || sourceGroup == null) {
            onSessionCleared()
            return
        }
        pending.invalidate()
        conversation =
            TtsConversationSource(
                accountRef = sourceAccount,
                groupIdHex = sourceGroup,
                sessionId = sessionId,
            ).also { mutableConversationSource.value = it }
        val tail =
            resolveInitialLiveTail(
                pager = resolvePager(sourceAccount, sourceGroup),
                queueTailId = controller.queuedMessageIds().lastOrNull(),
                capturedLiveTailId = capturedLiveTailId,
            )
        liveTailAttached = tail.attached
        lastKnownTimelineTailId = tail.knownTailId
    }

    /** Queue stopped or replaced by non-conversation speech: paging detaches. */
    fun onSessionCleared() {
        pending.invalidate()
        conversation = null
        mutableConversationSource.value = null
        liveTailAttached = true
        lastKnownTimelineTailId = null
    }

    /**
     * Gate for one live-continuation append. Extends only a session whose
     * newer edge still is the live tail — after paging away, an arriving
     * message would otherwise splice next to an unrelated older neighbour.
     * A timeline-window trim also moves the window's last id without any
     * arrival, so acceptance additionally requires the last verified tail to
     * still be present in the loaded window (advancing it on success), and
     * refuses while a deferred edge load owns the window. Rendered-hit preparation
     * leaves the audible window available for live continuation until it commits.
     */
    fun allowsLiveAppend(reconciledNativeWindow: Boolean = false): Boolean {
        val consultTimeline = liveTailAttached && (!pending.playbackDeferral || pending.renderedSeek)
        val convo = conversation
        return when {
            // A process-owned native window has already reconciled its ordered tail and gaps.
            reconciledNativeWindow -> consultTimeline
            convo == null -> true
            else -> {
                val records =
                    if (consultTimeline) {
                        resolvePager(convo.accountRef, convo.groupIdHex)?.timelineRecords().orEmpty()
                    } else {
                        emptyList()
                    }
                val knownTail = lastKnownTimelineTailId
                val accepted = knownTail != null && records.any { it.messageIdHex == knownTail }
                if (accepted) lastKnownTimelineTailId = records.last().messageIdHex
                accepted
            }
        }
    }

    /** Latest target wins; the old audible cursor remains untouched while loading. */
    fun requestSentenceSeek(
        messageIdHex: String,
        timelineAt: ULong,
        sentenceOrdinal: Int,
        projectionId: String,
    ): Boolean {
        val source =
            conversation?.takeIf {
                it.sessionId == controller.state.value.sessionId && sentenceOrdinal >= 0
            } ?: return false
        pending.invalidate()
        val generation = pending.requests.advance()
        return if (!controller.deferForTargetSeek()) {
            false
        } else {
            pending.targetSeek = true
            pending.playbackDeferral = true
            val direction = controller.seekDirectionFor(timelineAt)
            _edgeState.value = TtsHistoryEdgeState.Loading(direction)
            pending.job =
                scope.launch {
                    val (entry, prepared) =
                        controller.loadAndPrepareSeekTarget(
                            resolvePager = { resolvePager(source.accountRef, source.groupIdHex) },
                            messageIdHex = messageIdHex,
                            timelineAt = timelineAt,
                            dispatcher = preparationDispatcher,
                        ) { pending.requests.isCurrent(generation) }
                    pending.requests.runIfCurrent(generation) {
                        pending.targetSeek = false
                        pending.playbackDeferral = false
                        if (conversation != source || controller.state.value.sessionId != source.sessionId) {
                            return@runIfCurrent
                        }
                        val currentPager = resolvePager(source.accountRef, source.groupIdHex)
                        var installedTails: Pair<String?, String?>? = null
                        val committed =
                            entry != null &&
                                currentPager?.isEntryCurrent(entry) == true &&
                                controller.installSeekTargetAndObserveTail(
                                    TtsSeekTargetCommit(
                                        entry,
                                        sentenceOrdinal,
                                        source.sessionId,
                                        projectionId,
                                        prepared,
                                    ),
                                ) { before, after -> installedTails = before to after }
                        controller.settleEdgeRequest(
                            if (committed) TtsEdgeSettlement.Resolved else TtsEdgeSettlement.Retained,
                        )
                        _edgeState.value = if (committed) null else TtsHistoryEdgeState.Failed(direction)
                        if (committed) {
                            applySeekTailAttachment(currentPager, installedTails?.first, installedTails?.second)
                        }
                    }
                }
            true
        }
    }

    fun cancelPendingSeek() {
        if (pending.playbackDeferral) controller.settleEdgeRequest(TtsEdgeSettlement.Retained)
        pending.invalidate()
    }

    /** Reserve the intent before async projection, so an older tap cannot supersede a newer one. */
    internal fun requestRenderedSentenceSeek(
        messageIdHex: String,
        timelineAt: ULong,
        expectedSource: TtsConversationSource,
        resolveTarget: suspend () -> TtsRenderedSeekRequest?,
        onCommitted: () -> Unit,
    ): Boolean {
        val source =
            conversation?.takeIf { it == expectedSource && it.sessionId == controller.state.value.sessionId }
                ?: return false
        // Replacing a request cancels its work, but keeps the queue deferral armed.
        // An engine completion between invalidation and re-arming must retain the session.
        pending.invalidate()
        val deferred = controller.deferForTargetSeek()
        if (deferred) {
            val generation = pending.requests.advance()
            pending.targetSeek = true
            pending.playbackDeferral = true
            pending.renderedSeek = true
            // Keep speech and live arrivals running, but retain the terminal cursor until settlement.
            _edgeState.value = TtsHistoryEdgeState.Loading(controller.seekDirectionFor(timelineAt))
            pending.job =
                scope.launch {
                    var installedTails: Pair<String?, String?>? = null
                    val committed =
                        controller.installRenderedSeekWithinTimeout(
                            messageIdHex = messageIdHex,
                            sessionId = source.sessionId,
                            isCurrent = { pending.requests.isCurrent(generation) },
                            resolveTarget = resolveTarget,
                        ) { before, after ->
                            installedTails = before to after
                        }
                    pending.requests.runIfCurrent(generation) {
                        pending.targetSeek = false
                        pending.playbackDeferral = false
                        pending.renderedSeek = false
                        if (conversation != source || controller.state.value.sessionId != source.sessionId) {
                            return@runIfCurrent
                        }
                        controller.settleEdgeRequest(
                            if (committed) TtsEdgeSettlement.Resolved else TtsEdgeSettlement.Retained,
                        )
                        _edgeState.value = null
                        if (committed) {
                            val pager = resolvePager(source.accountRef, source.groupIdHex)
                            applySeekTailAttachment(pager, installedTails?.first, installedTails?.second)
                            onCommitted()
                        }
                    }
                }
        } else {
            controller.settleEdgeRequest(TtsEdgeSettlement.Retained)
        }
        return deferred
    }

    /** Moves to the next message; with [from], only while that message is still the one playing. */
    fun nextMessage(from: TtsMessageCursor? = null) {
        navigation.navigate(TtsWindowSentenceTarget.First) { defer -> controller.skipNextMessageFrom(from, defer) }
    }

    /** Moves to the previous message; with [from], only while that message is still the one playing. */
    fun previousMessage(from: TtsMessageCursor? = null) {
        navigation.navigate(TtsWindowSentenceTarget.First) { defer -> controller.skipPreviousMessageFrom(from, defer) }
    }

    fun nextSentence() {
        navigation.navigate(TtsWindowSentenceTarget.First) { defer -> controller.skipNextSentence(defer) }
    }

    fun previousSentence() {
        navigation.navigate(TtsWindowSentenceTarget.Last) { defer -> controller.skipPreviousSentence(defer) }
    }

    /** Applies an in-window navigation immediately or starts the matching bounded edge walk. */
    private val navigation =
        TtsHistoryNavigation(
            conversation = { conversation },
            beforeNavigate = {
                if (_edgeState.value is TtsHistoryEdgeState.Loading) {
                    if (pending.targetSeek) {
                        cancelPendingSeek()
                        true
                    } else {
                        false
                    }
                } else {
                    true
                }
            },
            startEdgeLoad = ::startEdgeLoad,
            clearEdge = { _edgeState.value = null },
        )

    /** Starts one edge walk and rejects its settlement after a newer history request. */
    private fun startEdgeLoad(
        convo: TtsConversationSource,
        direction: TtsHistoryDirection,
        targetSentence: TtsWindowSentenceTarget,
    ) {
        val startedGeneration = pending.requests.advance()
        pending.playbackDeferral = true
        _edgeState.value = TtsHistoryEdgeState.Loading(direction)
        pending.job =
            scope.launch {
                val isStale = { !pending.requests.isCurrent(startedGeneration) }
                val (pager, result) =
                    loadHistoryEdge(
                        resolvePager = { resolvePager(convo.accountRef, convo.groupIdHex) },
                        queuedMessages = controller::queuedMessagesSnapshot,
                        direction = direction,
                        isStale = isStale,
                    )
                val preparedExtension =
                    (result as? TtsHistoryEdgeWalk.Result.Found)?.let { found ->
                        controller.prepareWindowEntriesOffLock(found.entries, preparationDispatcher, isStale)
                    }
                pending.requests.runIfCurrent(startedGeneration) {
                    settlementAwaiterForTests?.invoke()
                    if (conversation != convo) return@runIfCurrent
                    if (result is TtsHistoryEdgeWalk.Result.Found) {
                        var applied = false
                        try {
                            pager?.let { resolvedPager ->
                                val tail =
                                    TtsHistoryProjection(controller).apply(
                                        TtsHistoryExtensionRequest(
                                            pager = resolvedPager,
                                            direction = direction,
                                            targetSentence = targetSentence,
                                            entries = result.entries,
                                            prepared = preparedExtension,
                                            liveTailAttached = liveTailAttached,
                                        ),
                                    )
                                if (tail != null) {
                                    applied = true
                                    liveTailAttached = tail.attached
                                    tail.knownTailId?.let { id -> lastKnownTimelineTailId = id }
                                }
                            }
                        } finally {
                            controller.settleEdgeRequest(
                                if (applied) TtsEdgeSettlement.Resolved else TtsEdgeSettlement.Retained,
                            )
                            _edgeState.value = null
                        }
                    } else {
                        _edgeState.value = settleNonFoundEdgeResult(controller, direction, result)
                    }
                    pending.playbackDeferral = false
                }
            }
    }
}

private fun TtsHistorySession.applySeekTailAttachment(
    pager: TtsHistoryPager?,
    tailBefore: String?,
    tailAfter: String?,
) {
    val tail =
        recomputeSeekLiveTailAttachment(
            pager = pager,
            tailBefore = tailBefore,
            tailAfter = tailAfter ?: controller.queuedMessageIds().lastOrNull(),
            wasAttached = liveTailAttached,
        )
    liveTailAttached = tail.attached
    tail.knownTailId?.let { id -> lastKnownTimelineTailId = id }
}
