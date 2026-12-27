@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.keyboard

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import dev.ipf.whitenoise.android.MainActivity

/** Replaces the window's router, for tests and previews hosted by an activity without one. */
internal val LocalHardwareShortcutRouter = staticCompositionLocalOf<HardwareShortcutRouter?> { null }

/** The router for this window, or null in previews and hosts without hardware shortcuts. */
@Composable
internal fun currentHardwareShortcutRouter(): HardwareShortcutRouter? =
    LocalHardwareShortcutRouter.current ?: (LocalActivity.current as? MainActivity)?.hardwareShortcuts

/**
 * Registers [onInvoke] as this composition's owner of [command], offered while [available]. A screen passes the
 * lambda its on-screen control already calls. Set [waiting] while the owner is still finding out whether it can
 * run the command. A command carried from a compact conversation runs here once this owner can take it, and
 * lapses when it cannot and is not waiting.
 */
@Composable
internal fun KeyboardShortcut(
    command: HardwareShortcutCommand,
    available: Boolean,
    waiting: Boolean = false,
    onInvoke: () -> Unit,
) {
    val router = currentHardwareShortcutRouter()
    val currentAvailable by rememberUpdatedState(available)
    val currentWaiting by rememberUpdatedState(waiting)
    val currentInvoke by rememberUpdatedState(onInvoke)
    val handler =
        remember(command) {
            HardwareShortcutHandler(command, { currentAvailable }, { currentWaiting }) { currentInvoke() }
        }
    DisposableEffect(router, handler) {
        val unregister = router?.register(handler)
        onDispose { unregister?.invoke() }
    }
    LaunchedEffect(router, handler) {
        // A carried command waits until Chats is uncovered, then runs here or lapses.
        val owner = router ?: return@LaunchedEffect
        snapshotFlow { owner.carriedFate(handler) }.collect { owner.settleCarried(handler) }
    }
}

/**
 * Makes hardware shortcuts unavailable while an in-window surface that owns input is composed: every command, or
 * with [chatsOnly] just the Chats commands, for a surface that replaces Chats beside an open conversation.
 */
@Composable
internal fun HardwareShortcutBlocker(chatsOnly: Boolean = false) {
    val router = currentHardwareShortcutRouter()
    DisposableEffect(router, chatsOnly) {
        val release = router?.block(chatsOnly)
        onDispose { release?.invoke() }
    }
}

/**
 * Tracks which side-by-side pane owns keyboard commands: the pane holding focus, otherwise the pane pressed
 * last. Until either pane is focused or pressed, neither owns them. Ctrl+Shift+F belongs to the conversation pane.
 */
@Stable
internal class ChatPaneKeyOwner {
    var listFocused by mutableStateOf(false)
    var conversationFocused by mutableStateOf(false)

    /** The pane pressed last, true for the list, or null until a pane is pressed. */
    var listPressedLast by mutableStateOf<Boolean?>(null)

    /** True when the conversation pane owns keyboard commands. */
    val conversationOwnsKeys: Boolean
        get() =
            when {
                conversationFocused -> true
                listFocused -> false
                else -> listPressedLast == false
            }
}

/**
 * Remembers the pane key owner and reports it to the window's router. The panes are split for the keyboard while the
 * list is on screen in a frame of its own ([listShown]), so the conversation does not cover Chats. A conversation
 * that is not on screen ([conversationShown]) owns no keys.
 */
@Composable
internal fun rememberChatPaneKeyOwner(
    listShown: Boolean,
    conversationShown: Boolean = true,
): ChatPaneKeyOwner {
    val router = currentHardwareShortcutRouter()
    val owner = remember { ChatPaneKeyOwner() }
    val currentListShown by rememberUpdatedState(listShown)
    val currentConversationShown by rememberUpdatedState(conversationShown)
    DisposableEffect(router, owner) {
        val detach =
            router?.attachPanes(
                split = { currentListShown },
                conversationOwnsKeys = { currentConversationShown && owner.conversationOwnsKeys },
            )
        onDispose { detach?.invoke() }
    }
    LaunchedEffect(listShown, conversationShown) {
        // A removed list pane reports no focus loss, so a new split starts with neither pane owning the keys.
        if (!listShown) owner.listFocused = false
        if (!listShown || !conversationShown) owner.listPressedLast = null
    }
    return owner
}

/** Records focus within, and presses on, the list pane ([list]) or the conversation pane for [owner]. */
internal fun Modifier.chatPaneKeyInput(
    owner: ChatPaneKeyOwner,
    list: Boolean,
): Modifier =
    onFocusChanged { state ->
        if (list) owner.listFocused = state.hasFocus else owner.conversationFocused = state.hasFocus
    }.pointerInput(owner, list) {
        awaitPointerEventScope {
            while (true) {
                // Observed on the initial pass and never consumed, so the pane's own gestures are unchanged.
                if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) {
                    owner.listPressedLast = list
                }
            }
        }
    }
