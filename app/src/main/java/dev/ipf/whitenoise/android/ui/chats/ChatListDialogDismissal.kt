package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState

/** Owned dialog states for [ChatsScreen] that dismiss together on notification takeover or account reset. */
internal class ChatListDialogDismissal(
    val showNewChatFlow: MutableState<Boolean>,
    val folderManagerOpen: MutableState<Boolean>,
    val newChatFlowLaunch: MutableState<NewMessageFlowLaunch?>,
)

/** Remembers chat-list blocking dialogs and dismisses them on notification arm, sign-out/wipe, or vanished rows. */
@Composable
internal fun rememberChatListBlockingDialogs(
    appState: WhiteNoiseAppState,
    visibleChatIds: Set<String>,
    actionSheetChatId: MutableState<String?>,
    signal: Long,
): ChatListDialogDismissal {
    val showNewChatFlow = rememberSaveable { mutableStateOf(false) }
    val folderManagerOpen =
        remember(appState.activeAccountRef, appState.runtimeGeneration) { mutableStateOf(false) }
    val newChatFlowLaunch =
        remember(appState.activeAccountRef, appState.runtimeGeneration) {
            mutableStateOf<NewMessageFlowLaunch?>(null)
        }
    val lastSignal = remember { mutableLongStateOf(signal) }
    if (signal != lastSignal.longValue) {
        lastSignal.longValue = signal
        showNewChatFlow.value = false
        newChatFlowLaunch.value = null
        folderManagerOpen.value = false
        actionSheetChatId.value = null
    }
    LaunchedEffect(appState.signOutInProgress, appState.wipeInProgress) {
        if (appState.signOutInProgress || appState.wipeInProgress) folderManagerOpen.value = false
    }
    LaunchedEffect(visibleChatIds, actionSheetChatId.value) {
        if (actionSheetChatId.value != null && actionSheetChatId.value !in visibleChatIds) {
            actionSheetChatId.value = null
        }
    }
    return remember(showNewChatFlow, folderManagerOpen, newChatFlowLaunch) {
        ChatListDialogDismissal(showNewChatFlow, folderManagerOpen, newChatFlowLaunch)
    }
}

/** Computes the return scroll head before presenting a profile sheet from the visible chat list. */
internal fun chatListProfileReturnHead(
    showArchived: Boolean,
    advancedFolder: Boolean,
    visibleItems: List<ChatListItem>,
): ChatListReturnHead? = if (showArchived || advancedFolder) null else chatListReturnHead(visibleItems)
