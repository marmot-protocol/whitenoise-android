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
    attachedToLiveTail: Boolean,
    private var readerStops: Long,
) {
    private var cursor = conversationAutoReadCursor(timeline)
    private var attachedBefore = attachedToLiveTail
    private var retryFrom: ConversationAutoReadCursor? = null

    /** True after a reader Stop or a declined warning in the visible chat, or a start refused for its language. */
    var stopped: Boolean = false
        private set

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
        retryFrom?.let { cursor = it }
        retryFrom = null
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
        if (eligible && waiting && playback != ConversationLivePlayback.OwnedQueue) return emptyList()
        val rows =
            if (eligible && playback == ConversationLivePlayback.Idle) {
                conversationMessagesAfterAutoReadCursor(timeline, cursor)
            } else {
                emptyList()
            }
        retryFrom = cursor.takeIf { rows.isNotEmpty() }
        // A window that empties while it reloads keeps its anchor, so the reload is not read as new.
        // A window back at the live tail counts as attached only once it has rows to anchor on.
        if (timeline.isNotEmpty()) {
            cursor = conversationAutoReadCursor(timeline)
            attachedBefore = attachedToLiveTail
        } else if (!attachedToLiveTail) {
            attachedBefore = false
        }
        return rows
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
            val rows =
                cursor
                    .arrivals(
                        timeline = controller.timeline,
                        attachedToLiveTail = !controller.hasMoreAfterTimeline,
                        visible = visible,
                        enabled = enabled(),
                        playback = conversationLivePlayback(playback, appState.ownsTtsAutoReadSession(group)),
                    ).filter(::speakable)
            // Later rows reach the queue through the continuation once this start commits.
            if (rows.isEmpty() || !start(rows.take(TTS_AUTO_READ_MAX_MESSAGES * 2))) return
        }
    }

    /** Returns true when the start was superseded and playback is idle again, so the rows can be tried now. */
    private suspend fun start(rows: List<TimelineMessage>): Boolean {
        val ownerIsCurrent = captureOwner()
        // Any explicit playback change before the queue is claimed cancels this start.
        val playbackIsCurrent = appState.ttsController.speechStartProjectionGuard()
        val ids = rows.map { it.record.messageIdHex }

        // A row deleted or invalidated during projection, consent or preparation cancels the start.
        fun canCommit(): Boolean = ownerIsCurrent() && visible() && ids.all(::stillSpeakable)

        val locale = Locale.getDefault()
        val entries = rows.mapNotNull { row -> project(row.record) }
        // Rows with nothing to read aloud are passed over, not retried.
        if (entries.isEmpty()) return false
        val result = speak(entries, locale, playbackIsCurrent, ::canCommit)
        val failed = result != LiveStart.Started && ownerIsCurrent() && enabled()
        if (failed) afterFailedStart(result)
        return failed && result == LiveStart.Superseded && appState.ttsController.state.value is TtsState.Idle
    }

    private fun stillSpeakable(id: String): Boolean {
        val row = controller.timeline.firstOrNull { it.record.messageIdHex == id }
        return row != null && speakable(row)
    }

    /** Other speech that began before the claim supersedes the start; it is not a failure. */
    private suspend fun speak(
        entries: List<TtsSpeakableEntry>,
        locale: Locale,
        playbackIsCurrent: () -> Boolean,
        canCommit: () -> Boolean,
    ): LiveStart {
        val confirmed =
            playbackIsCurrent() &&
                canCommit() &&
                appState.confirmTtsPlaybackTrust(locale) { playbackIsCurrent() && canCommit() }
        if (!playbackIsCurrent()) return LiveStart.Superseded
        val started =
            confirmed &&
                appState.speakAloudAutoRead(
                    group,
                    entries,
                    locale,
                    backgroundPreparation = true,
                    canCommit = canCommit,
                )
        return when {
            started -> LiveStart.Started
            confirmed && appState.readAloud.ttsLacksVoiceFor(locale) -> LiveStart.Refused
            else -> LiveStart.Failed
        }
    }

    /**
     * Keeps rows that could not be heard yet, because other speech began or the chat was hidden, for
     * later. A language without a voice would be refused for every arrival, so the lane goes quiet.
     * A declined warning counts as the reader's Stop. Other failures drop the rows rather than loop.
     */
    private fun afterFailedStart(result: LiveStart) {
        val heardLater =
            result == LiveStart.Superseded || !visible() || appState.ttsController.state.value !is TtsState.Idle
        when {
            heardLater -> cursor.retry()
            result == LiveStart.Refused -> cursor.stop()
        }
    }

    private enum class LiveStart {
        Started,
        Superseded,

        /** The language has no voice, so every later arrival would be refused too. */
        Refused,
        Failed,
    }
}
