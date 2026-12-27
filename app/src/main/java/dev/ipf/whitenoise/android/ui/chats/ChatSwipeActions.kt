package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.SwipeAction
import dev.ipf.whitenoise.android.state.SwipePreferenceState
import dev.ipf.whitenoise.android.ui.common.directionalSwipe
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberMessageReplySwipeState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** Mirrors the existing context-menu capabilities and intentionally offers no destructive or archive command. */
internal fun chatSwipeAllowed(
    action: SwipeAction,
    item: ChatListItem,
    activeAccountId: String?,
): Boolean {
    val actions = item.actions
    return when (action) {
        SwipeAction.ReadUnread ->
            if (item.effectiveHasUnread(activeAccountId)) {
                actions?.canMarkRead != false
            } else {
                !item.removedFromGroup(activeAccountId) && actions?.canMarkUnread != false
            }
        SwipeAction.MuteUnmute -> if (item.engineMuted()) actions?.canUnmute != false else actions?.canMute != false
        SwipeAction.PinUnpin ->
            !item.group.archived &&
                (if (item.pinned()) actions?.canUnpin != false else actions?.canPin != false)
        else -> false
    }
}

/** Reuses one owner list while its [parts] are equal, so a recomposition does not build a fresh key list. */
@Composable
internal fun rememberOwner(vararg parts: Any?): List<Any?> = remember(*parts) { parts.toList() }

/**
 * Holds the list guard that was current when this press began to swipe, or null before that. A search or filter change
 * since then refuses the swipe's action.
 */
private class ChatSwipeGuard {
    private val started = AtomicReference<AtomicBoolean?>()

    /** Takes the list guard's place after a cancel, so the same press can neither move the row nor act on it. */
    private val canceled = AtomicBoolean(false)

    /** Forgets the previous press. Nothing else does, so a cancel lasts until the finger lands again. */
    fun press() {
        started.set(null)
    }

    /** Starts the swipe under [scope] unless it is already running, and tells whether the row may follow the finger. */
    fun follow(scope: AtomicBoolean): Boolean {
        started.compareAndSet(null, scope)
        return started.get() !== canceled
    }

    fun allowsAction(): Boolean = started.get()?.get() == true

    /** Refuses the running swipe and any that the same press would still start. */
    fun cancel() {
        started.set(canceled)
    }
}

/** The action a chat row swipe toward [side] runs: negative is left, positive is right. */
private fun SwipePreferenceState.chatActionOn(side: Int): SwipeAction = if (side < 0) chatLeft else chatRight

/**
 * Entire row participates only when opted in; the normal tap, hold and selection content remains intact.
 * [acceptsInput] is watched without a recomposition; turning false cancels the running swipe, as [enabled] does.
 */
@Composable
internal fun ChatSwipeActions(
    owner: Any?,
    settings: SwipePreferenceState,
    enabled: Boolean,
    acceptsInput: () -> Boolean = { true },
    leftAllowed: Boolean,
    rightAllowed: Boolean,
    hasUnread: Boolean,
    isMuted: Boolean,
    isPinned: Boolean,
    gestureScope: () -> AtomicBoolean,
    onCommit: (SwipeAction) -> Unit,
    content: @Composable () -> Unit,
) {
    val left = settings.chatLeft != SwipeAction.Off
    val right = settings.chatRight != SwipeAction.Off
    val canRecognize by rememberUpdatedState<(Int) -> Boolean> { side ->
        enabled &&
            acceptsInput() &&
            when {
                side < 0 -> leftAllowed
                side > 0 -> rightAllowed
                else -> leftAllowed || rightAllowed
            }
    }
    val state = rememberMessageReplySwipeState("chat", listOf(owner, settings, left, right))
    var direction by remember(state) { mutableIntStateOf(1) }
    val commit by rememberUpdatedState(onCommit)
    val guard = remember(state) { ChatSwipeGuard() }
    val currentScope by rememberUpdatedState(gestureScope)
    DisposableEffect(state) {
        onDispose { state.cancel() }
    }
    // Keyed on the state as well: an updated row brings a new swipe, and a cancel must reach that one.
    LaunchedEffect(state, enabled, acceptsInput, leftAllowed, rightAllowed) {
        snapshotFlow(acceptsInput).collect { accepted ->
            if (!accepted || !canRecognize(direction)) {
                guard.cancel()
                state.cancel()
            }
        }
    }
    val action = settings.chatActionOn(direction)
    Box(
        Modifier.fillMaxWidth().directionalSwipe(
            owner = owner,
            settings = settings,
            left = left,
            right = right,
            onDistance = { distance, side ->
                if (guard.follow(currentScope())) {
                    direction = side
                    state.dragTo(distance, side)
                }
            },
            onRelease = { side ->
                state.release {
                    if (guard.allowsAction() && canRecognize(side)) commit(settings.chatActionOn(side))
                }
            },
            onCancel = state::cancel,
            canRecognize = { canRecognize(it) },
            onPress = guard::press,
        ),
    ) {
        if (!state.atRest && action != SwipeAction.Off) {
            ChatSwipeCue(action, direction, hasUnread, isMuted, isPinned)
        }
        Box(Modifier.absoluteOffset { IntOffset((state.displayedDistance * direction).roundToInt(), 0) }) { content() }
    }
}

/** Shows the next command using the same icons and localized labels as the chat context menu. */
@Composable
private fun BoxScope.ChatSwipeCue(
    action: SwipeAction,
    direction: Int,
    hasUnread: Boolean,
    isMuted: Boolean,
    isPinned: Boolean,
) {
    val (icon, label) =
        when (action) {
            SwipeAction.ReadUnread ->
                if (hasUnread) {
                    chatReadIcon(markRead = true) to R.string.chat_row_action_mark_read
                } else {
                    chatReadIcon(markRead = false) to R.string.chat_row_action_mark_unread
                }
            SwipeAction.MuteUnmute ->
                if (isMuted) {
                    R.drawable.ic_settings_notifications to R.string.chat_row_action_unmute
                } else {
                    R.drawable.ic_notifications_off to R.string.chat_row_action_mute
                }
            SwipeAction.PinUnpin ->
                if (isPinned) {
                    R.drawable.ic_unpin to R.string.chat_row_action_unpin
                } else {
                    R.drawable.ic_push_pin to R.string.chat_row_action_pin
                }
            else -> return
        }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Icon(
        painterResource(icon),
        contentDescription = stringResource(label),
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            Modifier
                .align(if ((direction < 0) == rtl) Alignment.CenterStart else Alignment.CenterEnd)
                .padding(horizontal = 16.dp)
                .size(24.dp)
                .testTag("chat.swipe.cue"),
    )
}

/**
 * Icon for a read-state command, shared by the row menu, selection bar, swipe cue and notification action (#3566).
 * The open envelope reads the chat and the dotted closed envelope marks it unread, so neither reuses the Select
 * checkmark.
 */
internal fun chatReadIcon(markRead: Boolean): Int = if (markRead) R.drawable.ic_mark_read else R.drawable.ic_mark_unread
