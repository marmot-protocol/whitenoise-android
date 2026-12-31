package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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

/** Only the shell's activity owner survives App Lock. Never retain the mounted screen or its callbacks. */
internal class PendingSearchReturn(
    val groupId: String,
    val account: String,
    val runtime: Int,
    val route: Int,
) {
    /** A different account, runtime or destination cannot inherit this handoff. */
    fun matches(
        chats: ChatsController,
        revision: Int,
    ) = account == chats.appState.activeAccountRef && runtime == chats.appState.runtimeGeneration && route == revision
}

/** Folder, unread and search changes stay on the list, so they do not advance the route stack. */
internal class ChatListActions(
    private val cancelRestoration: () -> Unit,
) {
    var revision = 0L
        private set

    var pendingReturn by mutableStateOf<PendingSearchReturn?>(null)

    /** A deliberate list action supersedes an older pending chat open. */
    fun changed() {
        revision++
        pendingReturn = null
        cancelRestoration()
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

/** Restore filters once. An interrupted row read resumes when the same shell returns after App Lock. */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.ReturnFromChatSearch(
    chats: ChatsController,
    search: MainShellGlobalSearchStateHolder,
    listOwner: () -> Long?,
    restoreFolder: (String?) -> Unit,
    open: (ChatListItem) -> Unit,
) {
    val currentOwner by rememberUpdatedState(listOwner)
    val currentOpen by rememberUpdatedState(open)
    val inChats = sectionState.sectionName == MainSection.Chats.name
    val selected = selectedChat.value
    LaunchedEffect(search.conversationReturn, search.isOpen, selected, inChats) {
        if (!inChats || (!search.isOpen && selected == null)) {
            val origin = search.finishConversationSearch() ?: return@LaunchedEffect
            restoreFolder(origin.previousFolderId)
            if (inChats && currentOwner() != null) rememberOrigin(chats, origin.groupId)
        }
    }
    val pending = listInput.pendingReturn
    LaunchedEffect(pending, chats, selected, inChats) {
        if (pending == null || listInput.pendingReturn !== pending) return@LaunchedEffect
        if (inChats && selected == null) {
            resumeReturn(pending, chats, search, { currentOwner() }) { currentOpen(it) }
        }
        // Cancellation leaves the request in the Activity. A newer list action clears it immediately.
        currentCoroutineContext().ensureActive()
        if (listInput.pendingReturn === pending) listInput.pendingReturn = null
    }
}

/** A same-account rebind may invalidate a read on unlock. Retry only for the same pending navigation. */
private suspend fun MainShellStateHolder.resumeReturn(
    pending: PendingSearchReturn,
    chats: ChatsController,
    search: MainShellGlobalSearchStateHolder,
    listOwner: () -> Long?,
    open: (ChatListItem) -> Unit,
) {
    val navigation = listOwner() ?: return
    val revision = search.navigationRevision()
    while (listInput.pendingReturn === pending && pending.matches(chats, shellNavigator.revision)) {
        currentCoroutineContext().ensureActive()
        val epoch = chats.bindEpoch
        reopenSearchOrigin(chats, pending.groupId, search, listOwner) {
            if (listInput.pendingReturn === pending) {
                listInput.pendingReturn = null
                open(it)
            }
        }
        if (epoch == chats.bindEpoch || navigation != listOwner() || revision != search.navigationRevision()) break
    }
}

/** Bind the return to the active account before starting a lookup that may outlive the screen. */
private fun MainShellStateHolder.rememberOrigin(
    chats: ChatsController,
    groupId: String,
) {
    val account = chats.boundAccountRef?.takeIf { it == chats.appState.activeAccountRef } ?: return
    listInput.pendingReturn =
        PendingSearchReturn(groupId, account, chats.appState.runtimeGeneration, shellNavigator.revision)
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
