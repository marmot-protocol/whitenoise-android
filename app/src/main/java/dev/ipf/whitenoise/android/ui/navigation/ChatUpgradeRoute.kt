package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.PlaybackConversationDestination
import dev.ipf.whitenoise.android.notifications.NotificationConversationUnavailableException
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.applyGroupState
import dev.ipf.whitenoise.android.state.dismissNotificationRouteCardsAsync
import dev.ipf.whitenoise.android.state.isStitchedSuccessorOf
import dev.ipf.whitenoise.android.state.readAfterRemovals
import dev.ipf.whitenoise.android.state.readChatUpgrade
import dev.ipf.whitenoise.android.state.readNotificationChatListProjection
import dev.ipf.whitenoise.android.state.runCatchingException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Reopen a stitched conversation under its real identity so the timeline, drafts and actions use a fresh
 * controller. An unstitched predecessor is re-read on open because the notice can age without a stream event.
 * The shell comes here with the open chat, or with null as soon as it closes, so this also notes each opening.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MainShellStateHolder.FollowChatUpgrade(
    controller: ConversationController?,
    chats: ChatsController,
) {
    // App Lock and Activity recreation leave this visit open. Only a new selection ends it.
    val shown = remember { arrayOfNulls<ConversationController>(1) }
    remember(controller) {
        shown[0]?.attachmentPresentation?.endVisit()
        shown[0] = controller?.apply { attachmentPresentation.beginVisit() }
        shown
    }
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
    // Keep the saved key for App Lock or recreation, but don't treat later pages as another launch.
    var deferred by remember(this, account) { mutableStateOf(false) }
    if (account == null || deferred) return
    val previous = restoreConversationIfReady(chats, account) ?: return
    LaunchedEffect(chats, account, previous, chats.bindEpoch, chats.appState.runtimeGeneration) {
        deferred = resolveSavedUpgrade(chats, account, previous) == ChatLookup.RetryOnRemount
    }
}

/** Only the shell's activity owner survives App Lock. Never retain the mounted screen or its callbacks. */
internal class PendingSearchReturn(
    val groupId: String,
    val account: String,
    val runtime: Int,
    val route: Int,
    val previousFolderId: String?,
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

    /** An accepted playback tap owns navigation even if its source turns out to be unavailable. */
    fun openPlaybackSource(
        requestId: Long,
        destination: PlaybackConversationDestination,
    ): TtsDestinationNavigationRequest {
        changed()
        return TtsDestinationNavigationRequest(
            requestId,
            destination.accountRef,
            destination.groupIdHex,
            destination.sessionId,
        )
    }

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
): ChatLookup {
    val runtime = chats.appState.runtimeGeneration
    val route = shellNavigator.revision
    val list = listInput.revision

    fun ownsRoute(): Boolean {
        val sameSession = runtime == chats.appState.runtimeGeneration && owner == chats.appState.activeAccountRef
        return sameSession && list == listInput.revision && route == shellNavigator.revision
    }

    do {
        val epoch = chats.bindEpoch
        val outcome = resolveMissingChat(chats, owner, previous) { finishSavedChat(previous, owner, it) }
        currentCoroutineContext().ensureActive()
        if (epoch == chats.bindEpoch || !ownsRoute()) return outcome
    } while (restoreConversationIfReady(chats, owner) == previous)
    return ChatLookup.Finished
}

/** Restore the search folder on each mount while App Lock can still interrupt the row read. */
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
    val currentFolder by rememberUpdatedState(restoreFolder)
    val inChats = sectionState.sectionName == MainSection.Chats.name
    val selected = selectedChat.value
    LaunchedEffect(search.conversationReturn, search.isOpen, selected, inChats) {
        if (!inChats || (!search.isOpen && selected == null)) {
            val origin = search.finishConversationSearch() ?: return@LaunchedEffect
            if (inChats && currentOwner() != null) {
                rememberOrigin(chats, origin.groupId, origin.previousFolderId)
            } else {
                currentFolder(origin.previousFolderId)
            }
        }
    }
    val pending = listInput.pendingReturn
    LaunchedEffect(pending, chats, selected, inChats) {
        if (pending == null || listInput.pendingReturn !== pending) return@LaunchedEffect
        val ownsList = selected == null && currentOwner() != null
        if (ownsList && pending.matches(chats, shellNavigator.revision)) {
            currentFolder(pending.previousFolderId)
            val outcome = resumeReturn(pending, chats, search, { currentOwner() }) { currentOpen(it) }
            if (outcome == ChatLookup.RetryOnRemount) return@LaunchedEffect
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
): ChatLookup {
    val navigation = listOwner() ?: return ChatLookup.Finished
    val revision = search.navigationRevision()
    var outcome = ChatLookup.Finished
    while (listInput.pendingReturn === pending && pending.matches(chats, shellNavigator.revision)) {
        currentCoroutineContext().ensureActive()
        val epoch = chats.bindEpoch
        outcome =
            reopenSearchOrigin(chats, pending.groupId, search, listOwner) {
                if (listInput.pendingReturn === pending) {
                    listInput.pendingReturn = null
                    open(it)
                }
            }
        val superseded = navigation != listOwner() || revision != search.navigationRevision()
        if (superseded) outcome = ChatLookup.Finished
        if (superseded || epoch == chats.bindEpoch) break
    }
    return outcome
}

/** Bind the return to the active account before starting a lookup that may outlive the screen. */
private fun MainShellStateHolder.rememberOrigin(
    chats: ChatsController,
    groupId: String,
    folder: String?,
) {
    val account = chats.boundAccountRef?.takeIf { it == chats.appState.activeAccountRef } ?: return
    listInput.pendingReturn =
        PendingSearchReturn(groupId, account, chats.appState.runtimeGeneration, shellNavigator.revision, folder)
}

/** Retire the old account's saved route and return before starting the new account's preload. */
internal fun MainShellStateHolder.claimAccountTransition(
    request: Long,
    source: String,
    target: String,
): QuickAccountSwitchTransition {
    listInput.changed()
    return QuickAccountSwitchTransition(request, source, target)
}

/** Keep a transient failure for the next mount without polling while this list stays visible. */
internal enum class ChatLookup { Finished, RetryOnRemount }

/** Return to the search origin only while this navigation still owns the list and no newer search took over. */
internal suspend fun MainShellStateHolder.reopenSearchOrigin(
    chats: ChatsController,
    groupId: String,
    search: MainShellGlobalSearchStateHolder,
    listOwner: () -> Long?,
    open: (ChatListItem) -> Unit,
): ChatLookup {
    val navigation = listOwner()
    val owner = chats.boundAccountRef?.takeIf { it == chats.appState.activeAccountRef }
    if (owner == null || navigation == null) return ChatLookup.Finished
    val revision = search.navigationRevision()
    val loaded = chats.chatItemForGroup(groupId)
    return if (loaded != null) {
        open(loaded)
        ChatLookup.Finished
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
): ChatLookup {
    val deletions = chats.locallyDeletedGroupCount
    var id = previous
    val revision = shellNavigator.revision
    val listRevision = listInput.revision
    val epoch = chats.bindEpoch
    val generation = chats.appState.runtimeGeneration

    // The projection may reveal another successor after the first upgrade lookup.
    fun deleted(target: String): Boolean {
        val removed = chats.locallyDeletedGroupIdsSince(deletions)
        val candidates = listOf(previous, id, target)
        return removed.any { gone -> candidates.any { it.equals(gone, ignoreCase = true) } }
    }

    fun current(target: String = id) =
        chats.isActiveBindEpoch(epoch) &&
            chats.boundAccountRef == owner &&
            chats.appState.activeAccountRef == owner &&
            chats.appState.runtimeGeneration == generation &&
            !deleted(target) &&
            listInput.revision == listRevision &&
            shellNavigator.revision == revision

    val record = if (current()) chats.readChatUpgrade(previous) else null
    id = record?.takeIf { it.isStitchedSuccessorOf(previous) }?.groupIdHex ?: previous
    currentCoroutineContext().ensureActive()
    if (!current()) return ChatLookup.Finished
    val loaded = chats.chatItemForGroup(id)
    return if (loaded != null) {
        resolved(loaded)
        ChatLookup.Finished
    } else {
        chats.resolveExactChat(owner, id, ::current, resolved)
    }
}

/** Only an ambiguous removal requires a fresh read. Unrelated insertions and window evictions are harmless. */
private suspend fun ChatsController.resolveExactChat(
    owner: String,
    id: String,
    current: (String) -> Boolean,
    resolved: (ChatListItem?) -> Unit,
): ChatLookup {
    while (current(id)) {
        val removals = ambiguousMembershipRemovalsRevision
        val row = runCatchingException { readAfterRemovals { appState.readNotificationChatListProjection(owner, id) } }
        currentCoroutineContext().ensureActive()
        if (removals == ambiguousMembershipRemovalsRevision) {
            val exact = row.getOrNull()
            if (current(exact?.groupIdHex ?: id)) {
                when {
                    exact != null -> resolved(projectChatRow(exact))
                    row.exceptionOrNull() is NotificationConversationUnavailableException -> resolved(null)
                    else -> return ChatLookup.RetryOnRemount
                }
            }
            break
        }
    }
    return ChatLookup.Finished
}
