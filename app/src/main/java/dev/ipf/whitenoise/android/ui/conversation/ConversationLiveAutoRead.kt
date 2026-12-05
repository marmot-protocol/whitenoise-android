package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TTS_AUTO_READ_MAX_MESSAGES
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.confirmTtsPlaybackTrust
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.state.isMessageDeleted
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

/** A natural end of the queue reports every message as complete; Stop clears the queue. */
private fun TtsState.Idle.completedQueue(): Boolean = messageCount > 0 && messageProgressFraction >= 1f

/**
 * Screen-local position of the last timeline row the live lane has handled.
 *
 * It is not a read watermark and stores no messages. Rows after it are arrivals.
 * It holds its position while arrivals cannot be spoken yet (hidden screen, other
 * speech) and moves to the tail once they are spoken, owned by the continuation, or
 * not eligible. A window that leaves the live tail, for example when paging history,
 * resets it without speaking. A conversation opened empty treats its first rows as arrivals.
 */
internal class ConversationLiveAutoReadCursor(
    timeline: List<TimelineMessage>,
) {
    private var cursor = conversationAutoReadCursor(timeline)
    private var attachedBefore = true
    private var queueAudible = false

    /** True after the reader stopped speech in this open conversation, or refused to start it. */
    var stopped: Boolean = false
        private set

    /**
     * Records a playback transition. Stopping an audible queue while this conversation is
     * visible keeps the lane quiet until the conversation is opened again. A queue that
     * finished on its own, or a stop while the app was hidden or locked, does not.
     */
    fun observePlayback(
        state: TtsState,
        visible: Boolean,
    ) {
        when (state) {
            is TtsState.Speaking, is TtsState.Paused -> queueAudible = true
            is TtsState.Idle -> {
                if (queueAudible && visible && !state.completedQueue()) stopped = true
                queueAudible = false
            }
            else -> Unit
        }
    }

    /** Keeps the lane quiet after a refused start, so it does not ask again for every arrival. */
    fun stop() {
        stopped = true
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
        attachedBefore = attachedToLiveTail
        val waiting = playback == ConversationLivePlayback.Busy || !visible
        val eligible = attached && enabled && !stopped
        if (eligible && waiting && playback != ConversationLivePlayback.OwnedQueue) return emptyList()
        val rows =
            if (eligible && playback == ConversationLivePlayback.Idle) {
                conversationMessagesAfterAutoReadCursor(timeline, cursor)
            } else {
                emptyList()
            }
        // A window that empties while it reloads keeps its anchor, so the reload is not read as new.
        if (timeline.isNotEmpty()) cursor = conversationAutoReadCursor(timeline)
        return rows
    }
}

/** True only while this conversation's auto-read queue still has speech; a finished queue keeps a stale owner key. */
internal fun WhiteNoiseAppState.ownsActiveTtsAutoReadSession(groupIdHex: String): Boolean =
    ownsTtsAutoReadSession(groupIdHex) && ttsController.state.value !is TtsState.Idle

private data class ConversationLiveInputs(
    val timeline: List<TimelineMessage>,
    val attachedToLiveTail: Boolean,
    val readVisible: Boolean,
)

/**
 * Speaks messages that arrive while a conversation with auto-read is open.
 *
 * The open-time backlog needs an unread boundary, and the process-owned continuation
 * only extends a queue that already exists, so an open chat with nothing unread stayed
 * silent. This lane starts a queue only when playback is idle; once it starts, the
 * continuation appends later arrivals. Rows that arrive while the screen is hidden are
 * spoken when it is visible again. The reader's own messages are never spoken.
 */
internal class ConversationLiveAutoRead(
    private val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    private val lifecycle: Lifecycle,
    private val captureOwner: () -> () -> Boolean,
    private val project: suspend (AppMessageRecordFfi) -> TtsSpeakableEntry?,
) {
    private val group = controller.group.groupIdHex
    private val cursor = ConversationLiveAutoReadCursor(controller.timeline)

    private fun readVisible(): Boolean =
        controller.boundAccountRef?.let { account -> appState.isConversationReadVisible(account, group) } == true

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
        combine(
            snapshotFlow {
                ConversationLiveInputs(controller.timeline, !controller.hasMoreAfterTimeline, readVisible())
            },
            appState.ttsController.state,
            lifecycle.currentStateFlow,
        ) { inputs, playback, _ -> inputs to playback }
            .collect { (inputs, playback) -> onChange(inputs, playback) }
    }

    private suspend fun onChange(
        inputs: ConversationLiveInputs,
        playback: TtsState,
    ) {
        val visible = inputs.readVisible && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        cursor.observePlayback(playback, visible)
        val rows =
            cursor
                .arrivals(
                    timeline = inputs.timeline,
                    attachedToLiveTail = inputs.attachedToLiveTail,
                    visible = visible,
                    enabled = enabled(),
                    playback = conversationLivePlayback(playback, appState.ownsTtsAutoReadSession(group)),
                ).filter(::speakable)
        // Later rows reach the queue through the continuation once this start commits.
        if (rows.isNotEmpty()) start(rows.take(TTS_AUTO_READ_MAX_MESSAGES * 2))
    }

    private suspend fun start(rows: List<TimelineMessage>) {
        val ownerIsCurrent = captureOwner()
        // Any explicit playback change before the queue is claimed cancels this start.
        val playbackIsCurrent = appState.ttsController.speechStartProjectionGuard()
        val ids = rows.map { it.record.messageIdHex }

        // A row deleted or invalidated during projection, consent or preparation cancels the start.
        fun rowsStillSpeakable(): Boolean =
            ids.all { id -> controller.timeline.firstOrNull { it.record.messageIdHex == id }?.let(::speakable) == true }

        fun canCommit(): Boolean = ownerIsCurrent() && visible() && rowsStillSpeakable()

        val entries = rows.mapNotNull { row -> project(row.record) }
        if (entries.isEmpty() || !playbackIsCurrent() || !canCommit()) return
        val locale = Locale.getDefault()
        val started =
            appState.confirmTtsPlaybackTrust(locale) { playbackIsCurrent() && canCommit() } &&
                playbackIsCurrent() &&
                appState.speakAloudAutoRead(
                    group,
                    entries,
                    locale,
                    backgroundPreparation = true,
                    canCommit = ::canCommit,
                )
        // A refused consent or language leaves playback idle in a still-eligible chat. Asking again for
        // every arrival would repeat the refusal, so the lane stays quiet until the chat is reopened.
        val refused = !started && appState.ttsController.state.value is TtsState.Idle
        if (refused && canCommit() && enabled()) cursor.stop()
    }
}
