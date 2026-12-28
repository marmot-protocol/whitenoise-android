package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatFolderChatIds
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatFolder
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.nativeFolderMembership
import dev.ipf.whitenoise.android.state.smartFolderAccountFacts
import dev.ipf.whitenoise.android.ui.common.PickerQuery
import dev.ipf.whitenoise.android.ui.common.rememberChatAliasMatches
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import java.util.Locale

/** Resolves all saved folders against the same bounded, eligible account-owned destinations. */
@Suppress("LongParameterList")
internal fun destinationFolderMembershipRows(
    appState: WhiteNoiseAppState,
    targets: List<ChatListItem>,
    groupTitleCopy: GroupTitleCopy,
    ownerAccountRef: String? = appState.activeAccountRef,
    ownerAccountIdHex: String? = appState.activeAccount?.accountIdHex,
    controller: ChatsController? = null,
): List<Pair<ChatFolder, List<String>>> {
    val accountRef = ownerAccountRef ?: return emptyList()
    val store = appState.chatFolderPreferences
    val eligibleIds =
        targets
            .map {
                it.group.groupIdHex
                    .trim()
                    .lowercase(Locale.ROOT)
            }.filter { it.isNotEmpty() }
            .distinct()
    val mutedGroupIds = targets.filter(ChatListItem::engineMuted).mapTo(hashSetOf()) { it.group.groupIdHex }
    val accountFacts = appState.smartFolderAccountFacts(accountRef, controller)
    return store
        .foldersFor(accountRef)
        .map { folder ->
            val native = appState.nativeFolderMembership(accountRef, folder.id)?.idSet
            val memberIds =
                native ?: chatFolderChatIds(
                    items = targets,
                    manualChatIds = store.membershipFor(accountRef, folder.id),
                    excludedChatIds = store.excludedChats(accountRef, folder.id),
                    rule = store.folderRule(accountRef, folder.id),
                    activeAccountIdHex = ownerAccountIdHex,
                    isMuted = { groupIdHex ->
                        groupIdHex in mutedGroupIds
                    },
                    displayTitle = { forwardTargetDisplayTitle(it, appState, accountRef, groupTitleCopy) },
                    accountFacts = accountFacts,
                ).mapTo(hashSetOf()) { it.trim().lowercase(Locale.ROOT) }
            folder to eligibleIds.filter(memberIds::contains)
        }
}

/**
 * Chat title resolved against the account that owns the chat list, so a
 * non-active destination account's rows never borrow the active account's
 * contact-name caches.
 */
internal fun forwardTargetDisplayTitle(
    item: ChatListItem,
    appState: WhiteNoiseAppState,
    ownerAccountRef: String?,
    copy: GroupTitleCopy,
): String =
    when {
        ownerAccountRef == null || ownerAccountRef == appState.activeAccountRef ->
            chatListItemDisplayTitle(item, appState, copy)
        item.sanitizedNamedTitle != null -> item.sanitizedNamedTitle.orEmpty()
        else ->
            GroupProjector.displayTitle(
                group = item.group,
                otherMemberAccount = item.presentationOtherMemberAccount,
                memberCount = item.presentationMemberCount,
                memberTitle = { appState.contactDisplayNameCached(ownerAccountRef, it) },
                copy = copy,
                conversationKind = item.projection?.conversationKind,
                soleSelfMember = item.presentationActiveAccountIsSoleMember,
                selfAccountIdHex = item.ownerAccountIdHex,
            )
    }

/** Keep the displayed label and order even when only an alias matched. */
@Composable
internal fun rememberForwardSearch(
    appState: WhiteNoiseAppState,
    targets: List<Pair<ChatListItem, String>>,
    owner: String?,
    ownerHex: String?,
    query: String,
): List<Pair<ChatListItem, String>> {
    if (query.isBlank()) return targets
    val search = remember(query) { PickerQuery(query) }
    val chats = remember(targets) { targets.map { it.first } }
    val matches = rememberChatAliasMatches(appState, chats, owner, ownerHex, search)
    return remember(targets, search, matches) {
        targets.filter { (item, title) ->
            search.matchesChatTitle(item, title) || item.group.groupIdHex in matches
        }
    }
}
