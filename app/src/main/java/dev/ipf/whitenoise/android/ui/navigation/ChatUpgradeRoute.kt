package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import dev.ipf.whitenoise.android.notifications.NotificationConversationUnavailableException
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.dismissNotificationRouteCardsAsync
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.state.readChatUpgrade
import dev.ipf.whitenoise.android.state.readNotificationChatListProjection
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.ui.chats.GlobalSearchState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * Reopen a stitched conversation under its real identity so the timeline, drafts and actions use a fresh
 * controller. An unstitched predecessor is re-read on open because the notice can age without a stream event.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.FollowChatUpgrade(
    controller: ConversationController?,
    chats: ChatsController,
) {
    if (controller == null || !controller.ownsRetainedForegroundPresentation) return
    val selected = selectedChat.value ?: return
    val previousId = selected.id
    val live = controller.group
    val cached = chats.groupRecordsById[previousId]
    val successor = live.successorGroupIdHex ?: cached?.successorGroupIdHex
    val verified = chats.upgrades.verified[previousId]
    val known = successor != null && successor in chats.groupRecordsById
    val retired = live.reinitialized || cached?.reinitialized == true || selected.group.reinitialized
    if (retired || verified != null || live.isStitchedSuccessorOf(previousId)) {
        LaunchedEffect(controller, previousId, live.groupIdHex, known, verified, chats.boundAccountRef) {
            refreshSelectedChatUpgrade(controller, chats, previousId)
        }
    }
}

/** Keep the existing route for an unjoined group and never replace a more recent selection. */
private suspend fun MainShellStateHolder.refreshSelectedChatUpgrade(
    controller: ConversationController,
    chats: ChatsController,
    previousId: String,
) {
    val before = controller.group
    val record = chats.readChatUpgrade(previousId) ?: return
    if (!controller.ownsRetainedForegroundPresentation || selectedChat.value?.id != previousId) return
    if (record.isStitchedSuccessorOf(previousId)) {
        chats.accountRef?.let { chats.appState.dismissNotificationRouteCardsAsync(it, previousId) }
        val item =
            chats.chatItemForGroup(record.groupIdHex)
                ?: ChatListItem(
                    group = record,
                    latest = null,
                    otherMemberAccount = null,
                    memberCount = 0,
                    memberSnapshot = null,
                )
        val currentContext = selectedChatOpenContext.value
        val reboundContext =
            currentContext.notificationTarget
                ?.takeIf { it.groupIdHex.equals(previousId, ignoreCase = true) }
                ?.let { currentContext.copy(notificationTarget = it.copy(groupIdHex = record.groupIdHex)) }
                ?: currentContext
        // The replacement happens in the background, so a chat hidden behind the list stays hidden.
        dispatchShellNav(ShellNavEvent.OpenConversation(conversationRoute(item, reboundContext)), reveal = false)
    } else if (record.reinitialized && controller.group == before && before != record) {
        controller.applyGroupState(record)
    }
}

/** Keep immediate restoration for visible rows, deferring only the missing-id lookup to the effect. */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.RestoreChatOnLaunch(
    chats: ChatsController,
    account: String?,
) {
    val owner = account ?: return
    val previous = restoreConversationIfReady(chats, owner) ?: return
    LaunchedEffect(chats, owner, previous, chats.bindEpoch, chats.appState.runtimeGeneration) {
        resolveSavedUpgrade(chats, owner, previous)
    }
}

/** Folder, unread and search changes stay on the list, so they do not advance the route stack. */
internal class ChatListActions(
    private val cancelRestoration: () -> Unit,
) {
    var revision = 0L
        private set

    /** A deliberate list action supersedes an older pending chat open. */
    fun changed() {
        revision++
        cancelRestoration()
    }

    /** Recomposition can report the same state. Only new search input takes ownership. */
    fun search(
        state: MainShellGlobalSearchStateHolder,
        transform: (GlobalSearchState) -> GlobalSearchState,
    ) {
        val previous = state.navigationRevision()
        state.update(transform)
        if (previous != state.navigationRevision()) changed()
    }
}

/** Restore only after a definitive row or a confirmed missing group. Transient errors keep the route saved. */
internal suspend fun MainShellStateHolder.resolveSavedUpgrade(
    chats: ChatsController,
    owner: String,
    previous: String,
) {
    resolveMissingChat(chats, owner, previous) { finishSavedChat(previous, owner, it) }
}

/** Consume a return once. Restoring the home filters cancels the effect, so the shell scope owns any late read. */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.ReturnFromChatSearch(
    chats: ChatsController,
    search: MainShellGlobalSearchStateHolder,
    listOwner: () -> Long?,
    restoreFolder: (String?) -> Unit,
    open: (ChatListItem) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val currentOwner by rememberUpdatedState(listOwner)
    val currentOpen by rememberUpdatedState(open)
    val inChats = sectionState.sectionName == MainSection.Chats.name
    val selected = selectedChat.value
    LaunchedEffect(search.conversationReturn, search.isOpen, selected, inChats) {
        if (!inChats || (!search.isOpen && selected == null)) {
            val origin = search.finishConversationSearch() ?: return@LaunchedEffect
            restoreFolder(origin.previousFolderId)
            if (inChats) {
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    reopenSearchOrigin(chats, origin.groupId, search, { currentOwner() }) { currentOpen(it) }
                }
            }
        }
    }
}

/** Return to the search origin only while this navigation still owns the list and no newer search took over. */
internal suspend fun MainShellStateHolder.reopenSearchOrigin(
    chats: ChatsController,
    groupId: String,
    search: MainShellGlobalSearchStateHolder,
    listOwner: () -> Long?,
    open: (ChatListItem) -> Unit,
) {
    val navigation = listOwner() ?: return
    val owner = chats.boundAccountRef?.takeIf { it == chats.appState.activeAccountRef } ?: return
    val revision = search.navigationRevision()
    val loaded = chats.chatItemForGroup(groupId)
    if (loaded != null) {
        open(loaded)
    } else {
        resolveMissingChat(chats, owner, groupId) { item ->
            if (item != null && listOwner() == navigation && search.navigationRevision() == revision) open(item)
        }
    }
}

/** The loaded list is a window. Check for upgrades, then project an off-window row without moving that window. */
private suspend fun MainShellStateHolder.resolveMissingChat(
    chats: ChatsController,
    owner: String,
    previous: String,
    resolved: (ChatListItem?) -> Unit,
) {
    val revision = shellNavigator.revision
    val listRevision = listInput.revision
    val epoch = chats.bindEpoch
    val generation = chats.appState.runtimeGeneration

    fun current() =
        chats.isActiveBindEpoch(epoch) &&
            chats.boundAccountRef == owner &&
            chats.appState.activeAccountRef == owner &&
            chats.appState.runtimeGeneration == generation &&
            listInput.revision == listRevision &&
            shellNavigator.revision == revision

    if (!current()) return
    val record = chats.readChatUpgrade(previous)
    if (!current()) return
    val id = record?.takeIf { it.isStitchedSuccessorOf(previous) }?.groupIdHex ?: previous
    val loaded = chats.chatItemForGroup(id)
    if (loaded != null) {
        resolved(loaded)
    } else {
        runCatchingException { chats.appState.readNotificationChatListProjection(owner, id) }
            .onSuccess { if (current()) resolved(chats.projectChatRow(it)) }
            .onFailure { if (it is NotificationConversationUnavailableException && current()) resolved(null) }
    }
}
