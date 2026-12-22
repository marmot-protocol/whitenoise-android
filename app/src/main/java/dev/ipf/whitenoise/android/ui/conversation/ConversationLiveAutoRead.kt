package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TTS_AUTO_READ_MAX_MESSAGES
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.boundedSpeakableEntries
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.UniqueTimelineList
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.confirmTtsPlaybackTrust
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.state.isMessageDeleted
import dev.ipf.whitenoise.android.state.speakAloudAutoRead
import kotlinx.coroutines.flow.combine
import java.util.Locale

/** How playback affects arrivals in an open conversation. */
internal enum class ConversationLivePlayback {
    /** Nothing is queued, so an arrival may start a new auto-read queue. */
    Idle,

    /** This conversation's auto-read queue is speaking or paused; its continuation appends arrivals. */
    OwnedQueue,

    /** Other speech is preparing, playing or has failed; arrivals wait until it ends. */
    Busy,
}

internal fun conversationLivePlayback(
    state: TtsState,
    ownsAutoReadSession: Boolean,
): ConversationLivePlayback =
    when (state) {
        is TtsState.Idle -> ConversationLivePlayback.Idle
        is TtsState.Speaking, is TtsState.Paused ->
            if (ownsAutoReadSession) ConversationLivePlayback.OwnedQueue else ConversationLivePlayback.Busy
        else -> ConversationLivePlayback.Busy
    }

/**
 * Screen-local position of the last timeline row the live lane has handled.
 *
 * It is not a read watermark and never retains removed or superseded messages: while a
 * live [UniqueTimelineList] window is current it aliases that immutable list to avoid O(N)
 * cursor materialization on disabled arrivals, and materializes to detached IDs plus the
 * tail timestamp before any emptied or replaced window could be retained. Rows after it are
 * arrivals. It holds its position while arrivals cannot be spoken yet (hidden screen, other
 * speech) and moves to the tail once they are spoken, owned by the continuation, or not
 * eligible. A window that leaves the live tail, for example when paging history, resets it
 * without speaking. A conversation opened empty treats its first rows as arrivals.
 */
internal class ConversationLiveAutoReadCursor(
    timeline: List<TimelineMessage>,
    attachedToLiveTail: Boolean,
    private var readerStops: Long,
    deferAnchor: Boolean = true,
) {
    private var cursor: ConversationAutoReadCursor? =
        if (deferAnchor && timeline is UniqueTimelineList && timeline.isNotEmpty()) {
            null
        } else {
            conversationAutoReadCursor(timeline)
        }
    private var deferredAnchorTimeline: UniqueTimelineList? =
        (timeline as? UniqueTimelineList)?.takeIf { deferAnchor && it.isNotEmpty() }
    private var attachedBefore = attachedToLiveTail
    private var retryFrom: ConversationAutoReadCursor? = null

    /** True while holding a deferred live [UniqueTimelineList] alias instead of a detached cursor. */
    internal val retainsDeferredAnchor: Boolean
        get() = deferredAnchorTimeline != null

    /** True after a reader Stop or a declined warning in the visible chat, or a start refused for its language. */
    var stopped: Boolean = false
        private set

    /** Materializes [cursor] from any deferred immutable timeline snapshot only when arrivals must be diffed. */
    private fun materializeCursor(): ConversationAutoReadCursor {
        cursor?.let { return it }
        val resolved =
            deferredAnchorTimeline?.let(::conversationAutoReadCursor)
                ?: ConversationAutoReadCursor(emptySet(), 0uL)
        cursor = resolved
        deferredAnchorTimeline = null
        return resolved
    }

    /** Records [timeline] as the next cursor anchor without O(N) HashSet allocation when immutable. */
    private fun anchorAt(timeline: List<TimelineMessage>) {
        if (timeline is UniqueTimelineList && timeline.isNotEmpty()) {
            cursor = null
            deferredAnchorTimeline = timeline
        } else {
            cursor = conversationAutoReadCursor(timeline)
            deferredAnchorTimeline = null
        }
    }

    /**
     * Records the reader's Stop count. A Stop pressed while this conversation is visible keeps the
     * lane quiet; hiding the conversation (leaving, backgrounding or locking) arms it again.
     * Stops the app makes itself, such as an edited or deleted queued message, are not counted.
     */
    fun observe(
        readerStops: Long,
        visible: Boolean,
    ) {
        if (!visible) {
            stopped = false
        } else if (readerStops != this.readerStops) {
            stopped = true
        }
        this.readerStops = readerStops
    }

    /** Keeps the lane quiet after a start refused for its language, so it is not retried for every arrival. */
    fun stop() {
        stopped = true
    }

    /** Hands the rows of the last [arrivals] call back, for a start that could not be heard yet. */
    fun retry() {
        retryFrom?.let {
            cursor = it
            deferredAnchorTimeline = null
        }
        retryFrom = null
    }

    /** Finalizes a pending arrival transaction at the last message ID actually accepted into the queue. */
    fun commitAccepted(
        timeline: List<TimelineMessage>,
        lastAcceptedMessageIdHex: String,
        attachedToLiveTail: Boolean,
    ) {
        val acceptedIndex = timeline.indexOfLast { it.record.messageIdHex == lastAcceptedMessageIdHex }
        if (acceptedIndex >= 0) {
            cursor = conversationAutoReadCursor(timeline.subList(0, acceptedIndex + 1))
            deferredAnchorTimeline = null
            attachedBefore = attachedToLiveTail
        }
        retryFrom = null
    }

    /** Detaches any deferred [UniqueTimelineList] alias into IDs plus tail timestamp before suspending. */
    fun detachDeferredAnchor() {
        if (deferredAnchorTimeline != null) materializeCursor()
    }

    /** Materializes any deferred list alias if [timeline] replaced or emptied it, never retaining old messages. */
    private fun releaseDeferredAnchorIfSuperseded(timeline: List<TimelineMessage>) {
        if (deferredAnchorTimeline != null && deferredAnchorTimeline !== timeline) {
            materializeCursor()
        }
    }

    /** Returns rows to speak now and moves the cursor past rows that need no later handling. */
    fun arrivals(
        timeline: List<TimelineMessage>,
        attachedToLiveTail: Boolean,
        visible: Boolean,
        enabled: Boolean,
        playback: ConversationLivePlayback,
    ): List<TimelineMessage> {
        val attached = attachedToLiveTail && attachedBefore
        val waiting = playback == ConversationLivePlayback.Busy || !visible
        val eligible = attached && enabled && !stopped
        if (eligible && waiting && playback != ConversationLivePlayback.OwnedQueue) {
            releaseDeferredAnchorIfSuperseded(timeline)
            return emptyList()
        }
        val activeCursor = if (eligible && playback == ConversationLivePlayback.Idle) materializeCursor() else null
        val rows =
            if (activeCursor != null) {
                conversationMessagesAfterAutoReadCursor(timeline, activeCursor)
            } else {
                emptyList()
            }
        retryFrom = activeCursor?.takeIf { rows.isNotEmpty() }
        // A window that empties while it reloads keeps its detached anchor (never message bodies),
        // so the reload is not read as new. A window back at the live tail counts as attached only
        // once it has rows to anchor on.
        if (timeline.isNotEmpty()) {
            anchorAt(timeline)
            attachedBefore = attachedToLiveTail
        } else {
            releaseDeferredAnchorIfSuperseded(timeline)
            if (!attachedToLiveTail) attachedBefore = false
        }
        return rows
    }

    /**
     * Reads additional live-tail rows that arrived while an in-flight batch awaited consent without
     * consuming [cursor] or overwriting [retryFrom], so [commitAccepted] advances only to accepted rows.
     */
    fun extendPendingArrivals(
        timeline: List<TimelineMessage>,
        attachedToLiveTail: Boolean,
        visible: Boolean,
        enabled: Boolean,
        playback: ConversationLivePlayback,
    ): List<TimelineMessage> {
        val attached = attachedToLiveTail && attachedBefore
        val eligible = attached && enabled && !stopped
        val ready = eligible && visible && playback == ConversationLivePlayback.Idle
        if (!ready || timeline.isEmpty()) return emptyList()
        return conversationMessagesAfterAutoReadCursor(timeline, materializeCursor())
    }
}

/** True only while this conversation's auto-read queue still has speech; a finished queue keeps a stale owner key. */
internal fun WhiteNoiseAppState.ownsActiveTtsAutoReadSession(groupIdHex: String): Boolean =
    ownsTtsAutoReadSession(groupIdHex) && ttsController.state.value !is TtsState.Idle

/**
 * Speaks messages that arrive while a conversation with auto-read is open.
 *
 * The open-time backlog needs an unread boundary, and the process-owned continuation
 * only extends a queue that already exists, so an open chat with nothing unread stayed
 * silent. This lane starts a queue only when playback is idle; once it starts, the
 * continuation appends later arrivals. Rows that arrive while the screen is hidden are
 * spoken when it is visible again. The reader's own messages never start a queue.
 */
internal class ConversationLiveAutoRead(
    private val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    private val lifecycle: Lifecycle,
    private val captureOwner: () -> () -> Boolean,
    private val project: suspend (AppMessageRecordFfi) -> TtsSpeakableEntry?,
) {
    private val group = controller.group.groupIdHex
    private val cursor =
        ConversationLiveAutoReadCursor(
            controller.timeline,
            attachedToLiveTail = !controller.hasMoreAfterTimeline,
            readerStops = appState.readAloud.ttsReaderStops,
            deferAnchor = !appState.isConversationAutoRead(group),
        )

    private fun readVisible(): Boolean {
        val account = controller.boundAccountRef ?: return false
        return appState.isConversationReadVisible(account, group)
    }

    private fun visible(): Boolean = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && readVisible()

    private fun enabled(): Boolean =
        appState.ttsCanOfferPlayback &&
            appState.isConversationAutoRead(group) &&
            controller.acceptsConversationActionOwner(controller.boundAccountRef, group)

    private fun speakable(row: TimelineMessage): Boolean =
        !controller.isMessageMine(row.record) &&
            !row.record.invalidated &&
            row.projected?.invalidationStatus == null &&
            !controller.isMessageDeleted(row.record.messageIdHex)

    /** Runs until the conversation's reveal effect is cancelled. */
    suspend fun listen() {
        // Each change only wakes the lane, which then reads current values. A change batched while a
        // start was pending therefore cannot replay an older timeline or an idle state that has passed.
        combine(
            snapshotFlow { Triple(controller.timeline, controller.hasMoreAfterTimeline, readVisible()) },
            appState.ttsController.state,
            lifecycle.currentStateFlow,
        ) { _, _, _ -> }
            .collect { onChange() }
    }

    private suspend fun onChange() {
        // A start superseded by speech that has already ended gets one more pass, as no change is left to wake it.
        repeat(2) {
            val visible = visible()
            cursor.observe(appState.readAloud.ttsReaderStops, visible)
            val playback = appState.ttsController.state.value
            val atLiveTail = !controller.hasMoreAfterTimeline
            val livePlayback = conversationLivePlayback(playback, appState.ownsTtsAutoReadSession(group))
            // Retain cursor responsibility until the owned queue has actually accepted outstanding arrivals.
            val effectiveTimeline =
                if (livePlayback == ConversationLivePlayback.OwnedQueue) {
                    acceptedOwnedTimelinePrefix(controller.timeline, appState.ttsController.queuedMessageIds())
                } else {
                    controller.timeline
                }
            val allRows =
                cursor
                    .arrivals(
                        timeline = effectiveTimeline,
                        attachedToLiveTail = atLiveTail,
                        visible = visible,
                        enabled = enabled(),
                        playback = livePlayback,
                    ).filter(::speakable)
            // Later rows reach the queue through the continuation once this start commits.
            val cap = TTS_AUTO_READ_MAX_MESSAGES * 2
            if (allRows.isEmpty() || !start(allRows.take(cap), atLiveTail)) return
        }
    }

    /** Returns true when the start was superseded and playback is idle again, so the rows can be tried now. */
    private suspend fun start(
        rows: List<TimelineMessage>,
        startedAtLiveTail: Boolean,
    ): Boolean {
        cursor.detachDeferredAnchor()
        val ownerIsCurrent = captureOwner()
        // Any explicit playback change before the queue is claimed cancels this start.
        val playbackIsCurrent = appState.ttsController.speechStartProjectionGuard()
        val locale = Locale.getDefault()
        val projected = rows.mapNotNull { row -> project(row.record) }
        val initialEntries = boundedSpeakableEntries(projected)
        // Rows with nothing to read aloud are passed over, not retried.
        if (initialEntries.isEmpty()) return false
        val result = speak(initialEntries, startedAtLiveTail, locale, ownerIsCurrent, playbackIsCurrent)
        val failed = result != LiveStart.Started && ownerIsCurrent() && enabled()
        if (failed) afterFailedStart(result)
        val retrySuperseded = result == LiveStart.Superseded && appState.ttsController.state.value is TtsState.Idle
        val retryStale = result == LiveStart.StaleEntries && appState.ttsController.state.value is TtsState.Idle
        return failed && (retrySuperseded || retryStale)
    }

    private fun canCommitEntries(
        entries: List<TtsSpeakableEntry>,
        ownerIsCurrent: () -> Boolean,
    ): Boolean =
        ownerIsCurrent() &&
            visible() &&
            entries.all { entry ->
                val row = controller.timeline.firstOrNull { it.record.messageIdHex == entry.messageIdHex }
                row != null && speakable(row) && controller.isCapturedTtsEntryCurrent(entry)
            }

    /** Other speech that began before the claim supersedes the start; it is not a failure. */
    private suspend fun speak(
        initialEntries: List<TtsSpeakableEntry>,
        startedAtLiveTail: Boolean,
        locale: Locale,
        ownerIsCurrent: () -> Boolean,
        playbackIsCurrent: () -> Boolean,
    ): LiveStart {
        val canCommitInitial = { canCommitEntries(initialEntries, ownerIsCurrent) }
        val confirmed =
            playbackIsCurrent() &&
                canCommitInitial() &&
                appState.confirmTtsPlaybackTrust(locale) { playbackIsCurrent() && canCommitInitial() }
        return when {
            !playbackIsCurrent() -> LiveStart.Superseded
            !confirmed -> if (!canCommitInitial()) LiveStart.StaleEntries else LiveStart.Failed
            else -> {
                val entries = collectArrivalsAfterConsent(initialEntries)
                val canCommit = { canCommitEntries(entries, ownerIsCurrent) }
                if (!playbackIsCurrent()) {
                    LiveStart.Superseded
                } else {
                    val capturedTail = controller.capturedLiveTailForEntries(entries, startedAtLiveTail)
                    val started =
                        appState.speakAloudAutoRead(
                            group,
                            entries,
                            locale,
                            backgroundPreparation = true,
                            capturedLiveTailId = capturedTail,
                            canCommit = canCommit,
                        )
                    if (started) {
                        cursor.commitAccepted(
                            controller.timeline,
                            entries.last().messageIdHex,
                            attachedToLiveTail = !controller.hasMoreAfterTimeline,
                        )
                    }
                    resolveLiveStartOutcome(started, appState.readAloud.ttsLacksVoiceFor(locale), canCommit())
                }
            }
        }
    }

    /** Collects additional live-tail rows that arrived while waiting for first-use consent. */
    private suspend fun collectArrivalsAfterConsent(initialEntries: List<TtsSpeakableEntry>): List<TtsSpeakableEntry> {
        val remaining = TTS_AUTO_READ_MAX_MESSAGES - initialEntries.size
        if (controller.hasMoreAfterTimeline || remaining <= 0) return initialEntries
        val playback =
            conversationLivePlayback(
                appState.ttsController.state.value,
                appState.ownsTtsAutoReadSession(group),
            )
        val moreRows =
            cursor
                .extendPendingArrivals(
                    timeline = controller.timeline,
                    attachedToLiveTail = !controller.hasMoreAfterTimeline,
                    visible = visible(),
                    enabled = enabled(),
                    playback = playback,
                ).filter(::speakable)
        val existingIds = initialEntries.mapTo(hashSetOf()) { it.messageIdHex }
        val freshRows = moreRows.filter { it.record.messageIdHex !in existingIds }
        val projectedMore = freshRows.take(remaining).mapNotNull { row -> project(row.record) }
        return if (projectedMore.isEmpty()) initialEntries else boundedSpeakableEntries(initialEntries + projectedMore)
    }

    /**
     * Keeps rows that could not be heard yet, because other speech began or the chat was hidden, for
     * later. A language without a voice would be refused for every arrival, so the lane goes quiet.
     * A declined warning counts as the reader's Stop. Other failures drop the rows rather than loop.
     */
    private fun afterFailedStart(result: LiveStart) {
        val retryable = result == LiveStart.Superseded || result == LiveStart.StaleEntries
        val heardLater = retryable || !visible() || appState.ttsController.state.value !is TtsState.Idle
        when {
            heardLater -> cursor.retry()
            result == LiveStart.Refused -> cursor.stop()
        }
    }
}

private enum class LiveStart {
    Started,
    Superseded,
    StaleEntries,

    /** The language has no voice, so every later arrival would be refused too. */
    Refused,
    Failed,
}

private fun resolveLiveStartOutcome(
    started: Boolean,
    lacksVoice: Boolean,
    entriesStillCurrent: Boolean,
): LiveStart =
    when {
        started -> LiveStart.Started
        lacksVoice -> LiveStart.Refused
        !entriesStillCurrent -> LiveStart.StaleEntries
        else -> LiveStart.Failed
    }

/** Limits an owned-queue cursor advance to the prefix of [timeline] already accepted by the active queue. */
internal fun acceptedOwnedTimelinePrefix(
    timeline: List<TimelineMessage>,
    queuedIds: List<String>,
): List<TimelineMessage> {
    if (queuedIds.isEmpty()) return emptyList()
    val accepted = queuedIds.filterTo(hashSetOf(), String::isNotEmpty)
    val lastAcceptedIndex = timeline.indexOfLast { it.record.messageIdHex in accepted }
    return if (lastAcceptedIndex >= 0) timeline.subList(0, lastAcceptedIndex + 1) else emptyList()
}
