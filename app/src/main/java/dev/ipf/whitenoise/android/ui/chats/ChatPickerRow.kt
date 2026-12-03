package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/** [item] as a picker choice that the entity picker sheet draws as a [ChatPickerRow]. */
internal fun chatPickerItem(
    item: ChatListItem,
    title: String,
): WhiteNoisePickerItem = WhiteNoisePickerItem(id = item.id.lowercase(Locale.ROOT), title = title, chat = item)

/**
 * A chat offered for selection outside the chat list (Forward, Share, Add to groups, Make admin). It is the chat
 * list's own [ChatRow] in selection mode, so every list of chats shows the same avatar, title, last message,
 * timestamp and unread count, with the selection checkbox on the leading edge. Selection mode turns off avatar
 * navigation and long-press actions; a hold does not toggle the row on release. Without [selectable] the row only
 * reads, as in a folder preview. [testTag] replaces the chat list's row tag for pickers that tag their choices.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ChatPickerRow(
    appState: WhiteNoiseAppState,
    item: ChatListItem,
    selected: Boolean,
    onToggle: (String) -> Unit,
    title: String? = null,
    ownerAccountRef: String? = appState.activeAccountRef,
    ownerAccountIdHex: String? = appState.accounts.firstOrNull { it.label == ownerAccountRef }?.accountIdHex,
    enabled: Boolean = true,
    selectable: Boolean = true,
    modifier: Modifier = Modifier,
    testTag: String = "chat.row.${item.id}",
) {
    ChatRow(
        item = item,
        appState = appState,
        accountRef = ownerAccountRef,
        ownerAccountIdHex = ownerAccountIdHex,
        titleOverride = title,
        isMuted = item.engineMuted(),
        selectionMode = selectable,
        selected = selected && selectable,
        interactionsEnabled = enabled && selectable,
        onClick = { onToggle(item.group.groupIdHex) },
        onOpenProfile = {},
        modifier = modifier,
        rowTestTag = testTag,
    )
}
