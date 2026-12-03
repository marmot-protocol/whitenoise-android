package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/** Material's disabled-content opacity for a chat that cannot be chosen right now. */
private const val DISABLED_CHAT_PICKER_ROW_ALPHA = 0.38f

/**
 * The current chat list row for a picker's [item], or [item] when this account's list no longer holds it. Pickers keep
 * their choices while previews, timestamps and unread counts move on, so rows read the live copy when drawing.
 */
internal fun WhiteNoiseAppState.liveChatListItem(item: ChatListItem): ChatListItem =
    (chatListItems.asSequence() + archivedChatListItems.asSequence()).firstOrNull {
        it.group.groupIdHex == item.group.groupIdHex && it.ownerAccountIdHex == item.ownerAccountIdHex
    } ?: item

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
 * reads, as in a folder preview, and offers no action to TalkBack. A row that is not [enabled] is dimmed and
 * announced as disabled. [testTag] replaces the chat list's row tag for pickers that tag their choices.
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
        modifier =
            modifier
                .then(if (enabled) Modifier else Modifier.alpha(DISABLED_CHAT_PICKER_ROW_ALPHA))
                .then(if (enabled && selectable) Modifier else Modifier.semantics { disabled() }),
        rowTestTag = testTag,
    )
}
