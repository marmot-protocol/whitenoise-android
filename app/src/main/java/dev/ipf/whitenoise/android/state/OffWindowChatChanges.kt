package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AccountAttentionStateFfi
import dev.ipf.marmotkit.ChatListUpdateTriggerFfi
import dev.ipf.marmotkit.MarmotEventFfi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

/**
 * MarmotKit sends its account totals and its chat-list rows separately, so one message moves them apart for a moment.
 * Waiting this long lets them agree again, and folds a burst of changes into one.
 */
internal const val OFF_WINDOW_SETTLE_MS = 500L

/** The longest a change waits to settle, as messages streaming into a loaded chat could otherwise hold it for good. */
private const val OFF_WINDOW_MAX_WAIT_MS = 2_000L

/** Projection updates a message causes by itself. They bring its chat into the loaded rows, which then show it. */
private val MESSAGE_TRIGGERS =
    setOf(
        ChatListUpdateTriggerFfi.NEW_LAST_MESSAGE,
        ChatListUpdateTriggerFfi.LAST_MESSAGE_DELETED,
        ChatListUpdateTriggerFfi.LAST_MESSAGE_CONTENT_CHANGED,
        ChatListUpdateTriggerFfi.LATEST_MESSAGE_DELIVERY_CHANGED,
    )

/** Counts the group changes reported for chats that have no loaded row, across accounts. Main thread only. */
internal class OffWindowChatEvents {
    var revision by mutableLongStateOf(0L)
        private set

    /** Counts what the user did here to such chats. Kept apart from [revision], because it must show at once. */
    var actions by mutableLongStateOf(0L)
        private set

    /** Records one change that no loaded row can show. */
    fun note() {
        revision += 1L
    }

    /** Records one finished action by the user that no loaded row can show. */
    fun noteAction() {
        actions += 1L
    }
}

/**
 * What is known about the chats outside the loaded rows: MarmotKit's account totals less what the loaded rows add to
 * them, and the [events] reported for those chats. Two equal values mean that nothing out there is known to have
 * changed. The totals are null while MarmotKit has no complete ones.
 */
internal data class OffWindowChats(
    val unreadMessages: Long?,
    val mentions: Long?,
    val unreadChats: Long?,
    val reminders: Long?,
    val events: Long,
)

/** The current [OffWindowChats]. Observable, because a change to a loaded row advances the row revision read here. */
internal fun ChatsController.offWindowChats(): OffWindowChats {
    forwardTargetsRevision // Observed, because the loaded rows summed below are not snapshot state.
    val events = appState.runtimeMirrors.offWindowEvents.revision
    val accountIdHex = boundAccountIdHex()
    val total =
        appState.runtimeMirrors.attention.latest
            ?.accounts
            ?.firstOrNull { it.accountIdHex == accountIdHex }
            ?.let { it.state as? AccountAttentionStateFfi.Ready }
            ?.total ?: return OffWindowChats(null, null, null, null, events)
    // MarmotKit's totals leave out archived, departed and invited chats, so the loaded rows' share does too.
    val counted = chatRows.filter { it.belongsInActiveChats() }
    // Its unread chats include those only marked unread, which it counts as reminders too.
    val unread = counted.filter { it.unreadCount > 0uL || it.manuallyMarkedUnread }
    return OffWindowChats(
        unreadMessages = total.unreadCount.toLong() - counted.sumOf { it.unreadCount.toLong() },
        mentions = total.unreadMentionCount.toLong() - counted.sumOf { it.unreadMentionCount.toLong() },
        unreadChats = total.unreadConversations.toLong() - unread.size,
        reminders = total.attentionOnlyConversations.toLong() - unread.count { it.unreadCount == 0uL },
        events = events,
    )
}

/**
 * Emits when chats outside the loaded rows change: at once for the user's own actions, and once settled for the rest,
 * such as a chat read on another device. A message in a loaded chat moves its row and the totals alike, so it emits
 * nothing.
 */
internal fun ChatsController.offWindowChanges(): Flow<Unit> {
    val events = appState.runtimeMirrors.offWindowEvents
    return merge(snapshotFlow { events.actions }.drop(1).map { }, settledOffWindowChanges())
}

/**
 * Emits once a change to [offWindowChats] has settled for [OFF_WINDOW_SETTLE_MS], or after [OFF_WINDOW_MAX_WAIT_MS]
 * when messages in loaded chats keep moving the totals. A difference that goes away again was only such a message, so
 * the wait starts anew with the next one.
 */
private fun ChatsController.settledOffWindowChanges(): Flow<Unit> =
    channelFlow {
        var seen = offWindowChats()
        var changedAt: Long? = null
        snapshotFlow { offWindowChats() }.collectLatest { now ->
            if (now != seen) {
                val clock = SystemClock.elapsedRealtime()
                val since = changedAt ?: clock.also { changedAt = it }
                delay(minOf(OFF_WINDOW_SETTLE_MS, since + OFF_WINDOW_MAX_WAIT_MS - clock))
                seen = now
                send(Unit)
            }
            changedAt = null
        }
    }

/** Notes [event] when it changes more than the messages of a chat without a loaded row. Called off the main thread. */
internal fun WhiteNoiseAppState.noteOffWindowChatEvent(event: MarmotEventFfi) {
    val (accountRef, groupIdHex) =
        when (event) {
            is MarmotEventFfi.GroupStateUpdated -> event.accountLabel to event.groupIdHex
            is MarmotEventFfi.GroupJoined -> event.accountLabel to event.groupIdHex
            is MarmotEventFfi.ProjectionUpdated ->
                event.update
                    .takeIf { it.update.chatListTrigger !in MESSAGE_TRIGGERS }
                    ?.let { it.accountLabel to it.update.groupIdHex }
            else -> null
        } ?: return
    val controller = chatsController ?: return
    controller.recomputeScope.launch {
        if (!controller.isCleared && controller.accountRef == accountRef) controller.noteOffWindowChange(groupIdHex)
    }
}

/** Notes a change to [groupIdHex] unless a loaded row shows it. */
internal fun ChatsController.noteOffWindowChange(groupIdHex: String) {
    if (!containsGroup(groupIdHex)) appState.runtimeMirrors.offWindowEvents.note()
}

/** Notes a finished action by the user on [groupIdHex] unless a loaded row shows it. */
internal fun ChatsController.noteOffWindowAction(groupIdHex: String) {
    if (!containsGroup(groupIdHex)) appState.runtimeMirrors.offWindowEvents.noteAction()
}

/**
 * Shows a finished action by the user on [groupIdHex], in its loaded row or in the lists that read it separately. Null
 * means that the chat is not known, so it may have no loaded row.
 */
internal fun ChatsController.reprojectAfterAction(groupIdHex: String?) {
    if (groupIdHex == null) appState.runtimeMirrors.offWindowEvents.noteAction() else noteOffWindowAction(groupIdHex)
    scheduleRecompute()
}
