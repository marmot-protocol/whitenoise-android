package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.audio.tts.TTS_AUTO_READ_MAX_MESSAGES
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureTtsAccountOwner
import dev.ipf.whitenoise.android.state.captureTtsAutoReadPolicy
import dev.ipf.whitenoise.android.state.isConversationReadVisible
import dev.ipf.whitenoise.android.ui.common.lifecycleOwner
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.Locale

/** A drained queue reports full progress; Stop reports none. */
private const val TTS_COMPLETE_PROGRESS = 1f

/**
 * Screen-local live watermark: the last row this screen has accounted for.
 *
 * It is not a read watermark and not a message store. It advances even when a row is
 * deliberately not spoken (own send, deleted, hidden or busy screen) so a later entry
 * never replays history, and it never moves backwards when the window pages into older
 * messages. Each row is therefore spoken at most once by this lane; a start abandoned
 * before it commits leaves that batch unspoken rather than risking a duplicate.
 */
internal class ConversationLiveAutoReadCursor(
    timeline: List<TimelineMessage>,
    initialState: TtsState,
) {
    private var cursor = conversationAutoReadCursor(timeline)
    private var stopped = false
    private var spoke = initialState is TtsState.Speaking || initialState is TtsState.Paused

    /** True once speech has left the entry state, e.g. the open-time backlog claimed its queue. */
    var observedActivity: Boolean = initialState !is TtsState.Idle
        private set

    fun arrivals(
        timeline: List<TimelineMessage>,
        state: TtsState,
        eligible: Boolean,
        isMine: (TimelineMessage) -> Boolean,
    ): List<TimelineMessage> {
        observe(state)
        val rows = conversationLiveIncomingAutoReadRows(timeline, cursor, isMine)
        val tail = conversationAutoReadCursor(timeline)
        if (tail.timelineOrder >= cursor.timelineOrder) cursor = tail
        return if (!stopped && eligible && state is TtsState.Idle) rows else emptyList()
    }

    /**
     * A drained queue ends at full progress; [TtsState.Idle] from Stop or a cancelled
     * preparation clears the queue with no progress. A manual Stop must not be undone by
     * the next arrival, only by leaving and re-entering the conversation.
     */
    private fun observe(state: TtsState) {
        if (state !is TtsState.Idle) observedActivity = true
        when (state) {
            is TtsState.Speaking, is TtsState.Paused -> spoke = true
            // Only a queue that actually spoke can be manually stopped: a refused or
            // cancelled preparation also lands here, and must not silence this lane.
            is TtsState.Idle ->
                if (spoke) {
                    val cleared = state.messageCount == 0 && state.messageProgressFraction < TTS_COMPLETE_PROGRESS
                    if (cleared) stopped = true
                    spoke = false
                }
            else -> Unit
        }
    }

    /** Rows still present, incoming and undeleted at commit time; a superseded row abandons the start. */
    fun stillIncoming(
        timeline: List<TimelineMessage>,
        rows: List<TimelineMessage>,
        isMine: (TimelineMessage) -> Boolean,
    ): List<TimelineMessage>? {
        val current = rows.map { row -> timeline.firstOrNull { it.id == row.id } ?: return null }
        return current.filter { row ->
            !isMine(row) &&
                row.projected?.deleted != true &&
                row.projected?.invalidationStatus == null
        }
    }
}

/**
 * One screen's live lane: a watermark, an ownership capture and a listener that only
 * ever *starts* an idle queue.
 */
private class ConversationLiveAutoReadLane(
    private val appState: WhiteNoiseAppState,
    private val controller: ConversationController,
    private val lifecycle: Lifecycle,
    private val entryUnreadCount: Int,
) {
    private val speech = appState.ttsController
    private val group = controller.group.groupIdHex
    private val account = controller.boundAccountRef
    private val accountIsCurrent = appState.captureTtsAccountOwner(account)
    private val cursor = ConversationLiveAutoReadCursor(controller.timeline, speech.state.value)
    private val isMine = { message: TimelineMessage -> controller.isMessageMine(message.record) }

    // Playback and lifecycle are ordinary flows: a snapshot read of StateFlow.value would
    // never re-evaluate on a playback transition, so mirror both into snapshot state.
    private val observedSpeech = mutableStateOf(speech.state.value)
    private val observedLifecycle = mutableStateOf(lifecycle.currentState)

    suspend fun listen() =
        coroutineScope {
            launch { speech.state.collect { observedSpeech.value = it } }
            launch { lifecycle.currentStateFlow.collect { observedLifecycle.value = it } }
            snapshotFlow {
                // The backlog lane owns the first start of a chat opened with unread rows;
                // only it knows the entry unread boundary.
                val backlogOwnsFirstStart = entryUnreadCount > 0 && !cursor.observedActivity
                controller.timeline to (eligible() && !backlogOwnsFirstStart)
            }.collect { (timeline, enabled) -> onTimeline(timeline, enabled) }
        }

    private suspend fun onTimeline(
        timeline: List<TimelineMessage>,
        enabled: Boolean,
    ) {
        val state = observedSpeech.value
        val rows = cursor.arrivals(timeline, state, enabled, isMine)
        // Never replace speaking, paused or preparing speech: a session this screen owns is
        // extended by the continuation, and manual speech is left alone.
        val idle = state as? TtsState.Idle ?: return
        if (rows.isEmpty() || appState.ownsTtsAutoReadSession(group)) return
        start(idle, rows.take(TTS_AUTO_READ_MAX_MESSAGES))
    }

    private suspend fun start(
        idle: TtsState.Idle,
        rows: List<TimelineMessage>,
    ) {
        val policyIsCurrent = appState.captureTtsAutoReadPolicy(group)
        // Our own start moves the controller to Preparing under a new session. Adopt that
        // session once, then require it: a manual start, another lane, a Stop or an engine
        // change cancels this preparation instead of speaking stale rows.
        var claim: Long? = null
        fun stillOurs(): Boolean {
            val current = speech.state.value
            val owner =
                when (current) {
                    is TtsState.Idle -> claim == null && current.sessionId == idle.sessionId
                    is TtsState.Preparing -> (claim ?: current.sessionId).also { claim = it } == current.sessionId
                    else -> false
                }
            return owner && policyIsCurrent() && eligible()
        }
        val live = cursor.stillIncoming(controller.timeline, rows, isMine) ?: return
        val entries = live.mapNotNull { row -> projectConversationTtsEntry(appState, controller, row.record) }
        if (entries.isNotEmpty() && stillOurs() && appState.confirmTtsPlaybackTrust(::stillOurs)) {
            appState.speakAloudAutoRead(
                group,
                entries,
                Locale.getDefault(),
                backgroundPreparation = true,
                canCommit = ::stillOurs,
            )
        }
    }

    @Suppress("ComplexCondition")
    private fun eligible(): Boolean =
        observedLifecycle.value == Lifecycle.State.RESUMED &&
            accountIsCurrent() &&
            controller.acceptsConversationActionOwner(account, group) &&
            appState.isConversationReadVisible(account.orEmpty(), group) &&
            appState.ttsHasUsableEngine &&
            appState.isConversationAutoRead(group)
}

/**
 * Speaks messages that arrive while this conversation is already open and idle.
 *
 * The open-time backlog lane needs an unread boundary, so a reader watching an
 * already-read chat never started a session and the process-owned continuation had no
 * queue to extend. This lane only ever starts an idle session in the foreground; once a
 * session exists the continuation owns every later append, so the two cannot speak the
 * same row. No background driving is implied: hidden or paused screens speak nothing.
 */
@Composable
internal fun ConversationLiveAutoReadEffect(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    chatId: String,
    entryUnreadCount: Int,
    transcriptReadyToReveal: Boolean,
) {
    val lifecycleOwner = LocalContext.current.lifecycleOwner()
    LaunchedEffect(controller, chatId, transcriptReadyToReveal) {
        if (!transcriptReadyToReveal) return@LaunchedEffect
        val lifecycle = lifecycleOwner?.lifecycle ?: return@LaunchedEffect
        ConversationLiveAutoReadLane(appState, controller, lifecycle, entryUnreadCount).listen()
    }
}
