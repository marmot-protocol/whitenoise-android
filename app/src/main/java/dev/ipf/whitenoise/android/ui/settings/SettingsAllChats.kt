package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.allLoadedFolderChats
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.ui.chats.chatPickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.profile.rememberProfileAccountWideGroups

/**
 * Every chat of the active account, archived ones included. The chat list holds only a window of recent chats,
 * so this reads the complete list from local storage, and the member lists missing from it, each time a picker
 * opens. Call it only from a picker or page that is on screen. The loaded chats are returned while the read is
 * pending and when it fails.
 */
@Composable
internal fun rememberAllAccountChats(appState: WhiteNoiseAppState): List<ChatListItem> {
    val snapshot = rememberProfileAccountWideGroups(appState, enabled = true).value.snapshot
    val owner = appState.activeAccountRef
    val active = appState.chatListItems
    val archived = appState.archivedChatListItems
    val rosterRevision = appState.profileGroupPickerRevision
    LaunchedEffect(snapshot) {
        val withoutPeople =
            snapshot
                ?.chatListItems(retained = emptyList())
                ?.filter { it.memberSnapshot == null && it.otherMemberAccount == null }
                .orEmpty()
        if (withoutPeople.isNotEmpty()) {
            snapshot?.resolveMembersBeyondWindow(withoutPeople.mapTo(HashSet()) { it.group.groupIdHex })
        }
    }
    return remember(appState, owner, snapshot, active, archived, rosterRevision) {
        val loaded = allLoadedFolderChats(active, archived)
        val ownsSnapshot = snapshot?.isCurrent == true && appState.groupPresentationChatsController?.accountRef == owner
        if (ownsSnapshot) snapshot.chatListItems(loaded) else loaded
    }
}

/** [chats] as picker rows with the titles the chat list shows. */
@Composable
internal fun rememberChatPickerRows(
    appState: WhiteNoiseAppState,
    chats: List<ChatListItem>,
): List<WhiteNoisePickerItem> {
    val groupTitleCopy = rememberGroupTitleCopy()
    val profileRevision = appState.profileRevisionForCompose
    return remember(appState, chats, profileRevision, groupTitleCopy) {
        chats.map { chatPickerItem(it, chatListItemDisplayTitle(it, appState, groupTitleCopy)) }
    }
}
