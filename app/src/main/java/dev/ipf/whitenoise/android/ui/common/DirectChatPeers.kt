package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.state.AccountWideForwardTargets
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.activeDirectMessagePeers
import dev.ipf.whitenoise.android.state.currentProjectedItems
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.state.groupPresentationChatsController
import dev.ipf.whitenoise.android.state.profileGroupPickerRevision
import dev.ipf.whitenoise.android.ui.profile.ProfileAccountWideGroupsHolder
import dev.ipf.whitenoise.android.ui.profile.rememberAccountWideChats

/** The members of a direct chat, the user included. */
private const val PAIR = 2

/**
 * The people [accountRef] has an accepted direct chat with, except those it is known to block. The chat list only loads
 * its newest chats, so the others come from the account's complete list. A surface that already reads that list passes
 * its [accountWide]; without one it is read here. Until that read succeeds only the loaded chats count, and for an
 * account that is not the active one the complete list is not read at all.
 */
@Composable
internal fun rememberDirectChatPeers(
    appState: WhiteNoiseAppState,
    accountRef: String,
    ownIds: Set<String>,
    accountWide: ProfileAccountWideGroupsHolder? = null,
): Set<String> {
    val controller = appState.groupPresentationChatsController?.takeIf { it.boundAccountRef == accountRef }
    val readable = controller?.takeIf { accountRef == appState.activeAccountRef }
    val holder = accountWide ?: rememberAccountWideChats(appState, accountRef)
    val older = rememberOlderDirectChatPeers(appState, holder, enabled = readable != null)
    val loaded = rememberLoadedDirectChatPeers(appState, controller)
    val blocks = appState.runtimeMirrors.blocks
    return remember(loaded, older, ownIds, accountRef, blocks.accountRef, blocks.revision) {
        val blocked = { person: String -> blocks.accountRef == accountRef && blocks.isBlocked(person) }
        (loaded + older - ownIds).filterNotTo(linkedSetOf(), blocked)
    }
}

/**
 * Peers in the loaded rows. The visible chat list is not used, because it stands still while a conversation covers it.
 */
@Composable
private fun rememberLoadedDirectChatPeers(
    appState: WhiteNoiseAppState,
    controller: ChatsController?,
): Set<String> {
    val chatsRevision = appState.forwardTargetsRevision
    val rosterRevision = appState.profileGroupPickerRevision
    return remember(controller, chatsRevision, rosterRevision) {
        controller?.currentProjectedItems().orEmpty().directChatPeers()
    }
}

/** Peers in the chats that only the complete list holds. A direct chat that names nobody has its members read first. */
@Composable
private fun rememberOlderDirectChatPeers(
    appState: WhiteNoiseAppState,
    holder: ProfileAccountWideGroupsHolder,
    enabled: Boolean,
): Set<String> {
    val snapshot = holder.current().snapshot?.takeIf { enabled }
    val rosterRevision = appState.profileGroupPickerRevision
    val unnamed = remember(snapshot, rosterRevision) { snapshot?.unnamedDirectChatIds().orEmpty() }
    LaunchedEffect(holder, snapshot, unnamed) {
        if (unnamed.isNotEmpty()) holder.readMembersLocally(unnamed)
    }
    return remember(snapshot, rosterRevision) {
        // The caller leaves out blocked people, from the loaded chats as well.
        snapshot?.items(dmPeerBlocked = { false }).orEmpty().directChatPeers()
    }
}

/** The chats in this list that are, or could turn out to be, direct chats whose other member is not known yet. */
private fun AccountWideForwardTargets.unnamedDirectChatIds(): Set<String> =
    missingMemberGroupIds { it.couldBeDirectChat() && listOf(it).directChatPeers().isEmpty() }

/**
 * Whether this is a direct chat if it has two members. The list can leave the kind of an unnamed chat open, and only
 * its members settle it, so this decides what to read and never whom to trust.
 */
private fun ChatListItem.couldBeDirectChat(): Boolean {
    val kind = projection?.conversationKind
    return GroupProjector.isDm(kind, memberCount = PAIR, group.name)
}

/**
 * The other people in the accepted direct chats among these. A chat of open kind counts only with its two members read:
 * a row that merely names a person is taken for a pair elsewhere, but it can be a group.
 */
private fun List<ChatListItem>.directChatPeers(): Set<String> {
    val pairs = filter { it.memberCount == PAIR || it.projection?.conversationKind == ChatConversationKindFfi.DIRECT }
    return activeDirectMessagePeers(pairs, emptySet())
}
