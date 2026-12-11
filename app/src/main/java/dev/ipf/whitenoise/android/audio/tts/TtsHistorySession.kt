package dev.ipf.whitenoise.android.audio.tts

import androidx.annotation.VisibleForTesting
import dev.ipf.marmotkit.AppMessageRecordFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

private const val RENDERED_SEEK_TIMEOUT_MS = 5_000L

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
}

/**
 * Routes transport navigation for the active read-aloud queue and, for
 * conversation-backed sessions, resolves edge hits by paging the canonical
 * timeline instead of letting the queue complete early. All entry points run
 * on the main thread — page loads run in [scope] guarded by a generation that
 * every invalidation (stop, replacement, conversation switch) advances.
 */
class TtsHistorySession internal constructor(
    private val controller: TtsController,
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
    private var liveTailAttached = true

    /** A transient audible-window reservation, unlike permanent tail detachment. */
    internal val liveAppendDeferred: Boolean
        get() = pending.playbackDeferral && !pending.renderedSeek

    /** Optional barrier used by concurrency tests at the guarded settlement boundary. */
    @VisibleForTesting
    internal var settlementAwaiterForTests: (() -> Unit)? = null

    // The live conversation tail as last verified against the timeline. A
    // genuine arrival keeps this id in the loaded window, a window trim drops
    // it — that asymmetry is what tells the two apart at append time.
    private var lastKnownTimelineTailId: String? = null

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
        val timelineTailId =
            resolvePager(sourceAccount, sourceGroup)
                ?.timelineRecords()
                ?.lastOrNull()
                ?.messageIdHex
        // A capped backlog start queues only the oldest slice, leaving the
        // queue tail mid-history. Claiming the live tail there would splice
        // arrivals next to unrelated old messages and strand the unqueued
        // remainder — the newer-edge walk pages it instead and reattaches
        // once the queue tail really is the timeline tail.
        liveTailAttached = timelineTailId != null && timelineTailId == controller.queuedMessageIds().lastOrNull()
        lastKnownTimelineTailId = timelineTailId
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
            val direction =
                if (timelineAt <
                    (controller.queuedMessagesSnapshot().firstOrNull()?.timelineAt ?: 0uL)
                ) {
                    TtsHistoryDirection.Older
                } else {
                    TtsHistoryDirection.Newer
                }
            _edgeState.value = TtsHistoryEdgeState.Loading(direction)
            pending.job =
                scope.launch {
                    val entry =
                        TtsSentenceSeekLoader(
                            resolvePager = { resolvePager(source.accountRef, source.groupIdHex) },
                            isCurrent = { pending.requests.isCurrent(generation) },
                        ).load(messageIdHex, timelineAt)
                    val prepared =
                        entry?.let {
                            controller.prepareMessageOffLock(it, preparationDispatcher) {
                                !pending.requests.isCurrent(generation)
                            }
                        }
                    pending.requests.runIfCurrent(generation) {
                        pending.targetSeek = false
                        pending.playbackDeferral = false
                        if (conversation != source ||
                            controller.state.value.sessionId != source.sessionId
                        ) {
                            return@runIfCurrent
                        }
                        val committed =
                            entry != null &&
                                controller.installSeekTarget(
                                    entry,
                                    sentenceOrdinal,
                                    source.sessionId,
                                    projectionId,
                                    prepared,
                                )
                        controller.settleEdgeRequest(
                            if (committed) TtsEdgeSettlement.Resolved else TtsEdgeSettlement.Retained,
                        )
                        _edgeState.value = if (committed) null else TtsHistoryEdgeState.Failed(direction)
                        if (committed) liveTailAttached = false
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
            val direction =
                if (timelineAt < (controller.queuedMessagesSnapshot().firstOrNull()?.timelineAt ?: 0uL)) {
                    TtsHistoryDirection.Older
                } else {
                    TtsHistoryDirection.Newer
                }
            _edgeState.value = TtsHistoryEdgeState.Loading(direction)
            pending.job =
                scope.launch {
                    val committed =
                        try {
                            kotlinx.coroutines.withTimeoutOrNull(RENDERED_SEEK_TIMEOUT_MS) {
                                val request = resolveTarget() ?: return@withTimeoutOrNull false
                                if (request.entry.messageIdHex != messageIdHex) return@withTimeoutOrNull false
                                controller.installRenderedSeekTarget(request, source.sessionId) {
                                    pending.requests.isCurrent(generation)
                                }
                            } == true
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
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
                            liveTailAttached = false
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
                val (pager, result) =
                    loadHistoryEdge(
                        resolvePager = { resolvePager(convo.accountRef, convo.groupIdHex) },
                        queuedMessages = controller::queuedMessagesSnapshot,
                        direction = direction,
                        isStale = { !pending.requests.isCurrent(startedGeneration) },
                    )
                val preparedExtension =
                    (result as? TtsHistoryEdgeWalk.Result.Found)?.let { found ->
                        controller.prepareWindowEntriesOffLock(found.entries, preparationDispatcher) {
                            !pending.requests.isCurrent(startedGeneration)
                        }
                    }
                pending.requests.runIfCurrent(startedGeneration) {
                    settlementAwaiterForTests?.invoke()
                    if (conversation != convo) return@runIfCurrent
                    // Every reachable branch settles the queue's edge deferral: a
                    // final chunk that finished mid-request parked instead of ending
                    // playback, and only these outcomes can say how it resolves.
                    when (result) {
                        is TtsHistoryEdgeWalk.Result.Found ->
                            try {
                                // Found is only reachable through a resolved pager.
                                pager?.let {
                                    val tail =
                                        controller.applyHistoryExtension(
                                            TtsHistoryExtensionRequest(
                                                pager = it,
                                                direction = direction,
                                                targetSentence = targetSentence,
                                                entries = result.entries,
                                                prepared = preparedExtension,
                                                liveTailAttached = liveTailAttached,
                                            ),
                                        )
                                    if (tail != null) {
                                        liveTailAttached = tail.attached
                                        tail.knownTailId?.let { id -> lastKnownTimelineTailId = id }
                                    }
                                }
                            } finally {
                                // An extension that landed already repositioned the
                                // parked terminal, one that was refused has nothing
                                // left to play. A throw must not strand either.
                                controller.settleEdgeRequest(TtsEdgeSettlement.Resolved)
                                _edgeState.value = null
                            }

                        TtsHistoryEdgeWalk.Result.EndOfHistory -> {
                            _edgeState.value = null
                            // Replaying the navigation call here instead would read
                            // a cursor the parked terminal has already moved.
                            controller.settleEdgeRequest(direction.endOfHistorySettlement())
                        }

                        TtsHistoryEdgeWalk.Result.Failed -> {
                            // Retry-by-re-tap needs the window and cursor intact.
                            controller.settleEdgeRequest(TtsEdgeSettlement.Retained)
                            _edgeState.value = TtsHistoryEdgeState.Failed(direction)
                        }

                        TtsHistoryEdgeWalk.Result.PageBound -> {
                            controller.settleEdgeRequest(TtsEdgeSettlement.Resolved)
                            _edgeState.value = null
                        }

                        // Unreachable: a stale walk means the generation already
                        // advanced, which the guard above rejected. Settling here
                        // would clobber whichever request re-armed since.
                        TtsHistoryEdgeWalk.Result.Stale -> Unit
                    }
                    pending.playbackDeferral = false
                }
            }
    }
}

/**
 * One bounded hunt for the nearest speakable record beyond a window edge:
 * project what the loaded timeline already holds, otherwise page toward the
 * edge until something speakable, a deterministic bound, or an error appears.
 */
private class TtsHistoryEdgeWalk(
    private val pager: TtsHistoryPager,
    private val direction: TtsHistoryDirection,
    private val isStale: () -> Boolean,
) {
    sealed interface Result {
        data class Found(
            val entries: List<TtsSpeakableEntry>,
        ) : Result

        data object EndOfHistory : Result

        data object PageBound : Result

        data object Failed : Result

        data object Stale : Result
    }

    suspend fun run(
        anchorId: String,
        anchorTimelineAt: ULong,
    ): Result {
        var anchorRecoveryAttempted = false
        var pagesLoaded = 0
        var result: Result? = null
        while (result == null) {
            val records = pager.timelineRecords()
            val anchorIndex = records.indexOfFirst { it.messageIdHex == anchorId }
            result =
                if (anchorIndex < 0) {
                    // The queue window and the timeline window drifted apart
                    // (the chat was scrolled elsewhere while listening). One
                    // recovery walk toward the anchor, then retryable failure.
                    recoverAnchor(anchorId, anchorTimelineAt, anchorRecoveryAttempted)
                        .also { anchorRecoveryAttempted = true }
                } else {
                    val found = projectBeyond(records, anchorIndex)
                    when {
                        found != null -> if (isStale()) Result.Stale else found
                        !hasMore() -> Result.EndOfHistory
                        pagesLoaded >= MAX_EDGE_PAGES_PER_REQUEST -> Result.PageBound
                        else -> {
                            pagesLoaded += 1
                            advanceOnePage()
                        }
                    }
                }
        }
        return result
    }

    private suspend fun recoverAnchor(
        anchorId: String,
        anchorTimelineAt: ULong,
        alreadyAttempted: Boolean,
    ): Result? =
        when {
            alreadyAttempted || !pager.ensureLoaded(anchorId, anchorTimelineAt) -> Result.Failed
            isStale() -> Result.Stale
            else -> null
        }

    private suspend fun advanceOnePage(): Result? {
        val advanced = if (direction == TtsHistoryDirection.Older) pager.loadOlder() else pager.loadNewer()
        return when {
            isStale() -> Result.Stale
            advanced -> null
            hasMore() -> Result.Failed
            else -> Result.EndOfHistory
        }
    }

    private fun hasMore(): Boolean =
        when (direction) {
            TtsHistoryDirection.Older -> pager.hasMoreBefore
            TtsHistoryDirection.Newer -> pager.hasMoreAfter
        }

    private suspend fun projectBeyond(
        records: List<AppMessageRecordFfi>,
        anchorIndex: Int,
    ): Result.Found? {
        val beyond =
            when (direction) {
                TtsHistoryDirection.Newer -> records.subList(anchorIndex + 1, records.size)
                TtsHistoryDirection.Older -> records.subList(0, anchorIndex).asReversed()
            }
        val nearestFirst = mutableListOf<TtsSpeakableEntry>()
        for (record in beyond.take(MAX_PROJECTION_ATTEMPTS_PER_REQUEST)) {
            pager.projectSpeakable(record)?.let(nearestFirst::add)
            if (nearestFirst.size >= EDGE_FILL_TARGET_MESSAGES) break
        }
        if (nearestFirst.isEmpty()) return null
        val ordered = if (direction == TtsHistoryDirection.Older) nearestFirst.asReversed() else nearestFirst
        return Result.Found(entries = ordered.toList())
    }
}

// One edge request pages at most this many canonical pages while hunting for
// the next speakable record, so a long run of filtered records stays bounded.
private const val MAX_EDGE_PAGES_PER_REQUEST = 6

// How many speakable messages one edge request projects into the window —
// enough to keep taps cheap without prefetching meaningful history.
private const val EDGE_FILL_TARGET_MESSAGES = 10

// Projection attempts one scan of the window may spend hunting for those
// speakable records. Sized to a full live timeline window, so a realistic
// window is scanned whole while an unbounded run of unspeakable records
// cannot pile up projection work on the main thread per tap. Exhausting it
// reads exactly like finding nothing more nearby.
private const val MAX_PROJECTION_ATTEMPTS_PER_REQUEST = 200

private suspend fun loadHistoryEdge(
    resolvePager: () -> TtsHistoryPager?,
    queuedMessages: () -> List<TtsQueuedMessage>,
    direction: TtsHistoryDirection,
    isStale: () -> Boolean,
): Pair<TtsHistoryPager?, TtsHistoryEdgeWalk.Result> {
    var pager: TtsHistoryPager? = null
    val result =
        try {
            pager = resolvePager()
            val queued = queuedMessages().filter { it.messageIdHex.isNotEmpty() }
            val anchor =
                if (direction == TtsHistoryDirection.Older) {
                    queued.firstOrNull()
                } else {
                    queued.lastOrNull()
                }
            val resolvedPager = pager
            if (resolvedPager == null || anchor == null) {
                TtsHistoryEdgeWalk.Result.Failed
            } else {
                TtsHistoryEdgeWalk(
                    resolvedPager,
                    direction,
                    isStale,
                ).run(anchor.messageIdHex, anchor.timelineAt)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            TtsHistoryEdgeWalk.Result.Failed
        }
    return pager to result
}
