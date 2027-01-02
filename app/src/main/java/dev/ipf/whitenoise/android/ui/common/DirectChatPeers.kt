package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activeDirectMessagePeers
import dev.ipf.whitenoise.android.state.currentProjectedItems
import dev.ipf.whitenoise.android.state.draftedAtSecondsSnapshot
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.missingRetainedRosters
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.state.readRetainedPickerMembersLocally
import dev.ipf.whitenoise.android.state.sortChatListItems
import dev.ipf.whitenoise.android.ui.profile.ProfileAccountWideGroupsHolder
import dev.ipf.whitenoise.android.ui.profile.rememberAccountWideChats

/** The members of a direct chat, the user included. */
private const val PAIR = 2

/**
 * The accepted direct-chat peers of [accountRef] in chat list order. Last known blocks still exclude their peers
 * when the block list cannot be read. Other accepted chats still count, including on an agent's profile.
 * The chat list only loads its newest chats, so the others come from the account's complete list; a loaded row is
 * live and counts instead of that list's copy. A surface that already reads the list passes its [accountWide];
 * without one it is read here. Until that read succeeds only the loaded chats count, and for an account that is not
 * the active one neither the complete list nor anyone's members are read.
 */
@Composable
internal fun rememberDirectChatPeers(
    appState: WhiteNoiseAppState,
    accountRef: String,
    ownIds: Set<String>,
    accountWide: ProfileAccountWideGroupsHolder? = null,
): List<String> {
    val controller = appState.groupPresentationChatsController?.takeIf { it.boundAccountRef == accountRef }
    val readable = controller?.takeIf { accountRef == appState.activeAccountRef }
    val holder = accountWide ?: rememberAccountWideChats(appState, accountRef)
    val snapshot = holder.current().snapshot?.takeIf { readable != null }
    // The visible chat list is not used for the loaded chats, because it stands still while a conversation covers it.
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val loaded =
        remember(controller, chatsRevision, rosterRevision) { controller?.currentProjectedItems().orEmpty() }
    // Every row the complete list holds is made here, on the thread that owns the chat list, so it is done once for
    // both uses and leaves out the groups.
    val older =
        remember(snapshot, rosterRevision, readable?.memberFetches?.invalidationRevision) {
            val noGroup = { row: ChatListRowFfi -> row.conversationKind != ChatConversationKindFfi.GROUP }
            snapshot?.items(needed = noGroup, dmPeerBlocked = { false }).orEmpty()
        }
    ReadDirectChatMembers(appState, readable, holder, older)
    val drafts =
        remember(appState, accountRef, readable, chatsRevision) {
            readable?.let { appState.draftStore.draftedAtSecondsSnapshot(accountRef) }.orEmpty()
        }
    val peers =
        remember(loaded, older, ownIds, drafts) {
            val ordered = sortChatListItems((loaded + older).filter { it.isPair() }) { drafts[it.group.groupIdHex] }
            activeDirectMessagePeers(ordered, ownIds).toList()
        }
    val blocks = appState.runtimeMirrors.blocks
    val blockedUsers = blocks.users.takeIf { blocks.accountRef == accountRef }.orEmpty()
    return remember(peers, blockedUsers) {
        val blockedIds = blockedUsers.mapTo(hashSetOf()) { it.publicKey.lowercase() }
        peers.filterNot { it in blockedIds }
    }
}

/**
 * Reads the members of every chat that may be a direct one but names nobody yet, from local storage. The loaded chats
 * of [controller] do not wait for the [older] ones of the complete list, and nothing else reads them while the chat
 * list is hidden. A roster that changes during a read is read again.
 */
@Suppress("FunctionNaming")
@Composable
private fun ReadDirectChatMembers(
    appState: WhiteNoiseAppState,
    controller: ChatsController?,
    holder: ProfileAccountWideGroupsHolder,
    older: List<ChatListItem>,
) {
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    val invalidation = controller?.memberFetches?.invalidationRevision
    val loaded =
        remember(controller, chatsRevision, rosterRevision, invalidation) {
            controller?.missingRetainedRosters { it.mayBeUnnamedDirectChat() }.orEmpty()
        }
    val unreadOlder =
        remember(older) {
            older
                .filter { it.memberSnapshot == null && it.mayBeUnnamedDirectChat() }
                .mapTo(hashSetOf()) { it.group.groupIdHex }
        }
    LaunchedEffect(controller, loaded, invalidation) {
        if (loaded.isNotEmpty()) controller?.readRetainedPickerMembersLocally(loaded)
    }
    LaunchedEffect(holder, holder.current().snapshot, unreadOlder, invalidation) {
        if (unreadOlder.isNotEmpty()) holder.readMembersLocally(unreadOlder)
    }
}

/**
 * Whether this chat is a direct one if it has two members, and its other member is not known yet. The list can leave
 * the kind of an unnamed chat open, and only its members settle it, so this decides what to read, never whom to trust.
 */
private fun ChatListItem.mayBeUnnamedDirectChat(): Boolean {
    val direct = GroupProjector.isDm(projection?.conversationKind, memberCount = PAIR, group.name)
    return direct && (!isPair() || activeDirectMessagePeers(listOf(this), emptySet()).isEmpty())
}

/**
 * Whether this chat is known to have two members. A chat of open kind needs them read: a row that merely names a person
 * is taken for a pair elsewhere, but it can be a group.
 */
private fun ChatListItem.isPair(): Boolean {
    val direct = projection?.conversationKind == ChatConversationKindFfi.DIRECT
    return direct || memberCount == PAIR
}
