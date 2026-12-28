package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.canonicalChatListGroupId
import dev.ipf.whitenoise.android.diagnostics.InteractionPerformance
import dev.ipf.whitenoise.android.diagnostics.PerformanceInteraction
import dev.ipf.whitenoise.android.state.ChatListActionOwner
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.SameInstanceKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** The visible filtered head the return scroll compares against, or null for archived and advanced views. */
internal fun chatListVisibleReturnHead(
    visibleItems: List<ChatListItem>,
    showArchived: Boolean,
    advancedFolder: Boolean,
): ChatListReturnHead? {
    val ordinaryView = !showArchived && !advancedFolder
    return if (ordinaryView) chatListReturnHead(visibleItems) else null
}

/**
 * Opens chats from the chat list with the list head the return scroll compares against.
 *
 * One instance lasts as long as the screen, so a changed chat does not hand every row a new callback. A tap reads
 * [latest] when it runs: the head it remembers is the head of the list the person tapped, not of an earlier one.
 */
internal class ChatListNavigation(
    private val latest: State<Inputs>,
) {
    /** What the screen's latest composition shows and how it opens a chat. */
    internal class Inputs(
        private val visibleItems: List<ChatListItem>,
        private val showArchived: Boolean,
        private val advancedFolder: Boolean,
        val onOpenGroup: (ChatListItem, String?, Boolean, visibleActiveListHead: ChatListReturnHead?) -> Unit,
    ) {
        /** The head of this list for the return scroll, or null for archived and advanced views. */
        fun visibleReturnHead() = chatListVisibleReturnHead(visibleItems, showArchived, advancedFolder)
    }

    /** Opens a chat from the visible list, remembering the list head for the return scroll. */
    fun openGroupFromVisibleList(
        item: ChatListItem,
        focusMessageId: String?,
        justCreated: Boolean,
    ) {
        InteractionPerformance.begin(PerformanceInteraction.CHAT_OPEN)
        val inputs = latest.value
        inputs.onOpenGroup(item, focusMessageId, justCreated, inputs.visibleReturnHead())
    }
}

/** Keeps one navigation holder and hands it the latest list, folder and callbacks. */
@Composable
internal fun rememberChatListNavigation(
    visibleItems: List<ChatListItem>,
    showArchived: Boolean,
    advancedFolder: Boolean,
    onOpenGroup: (ChatListItem, String?, Boolean, visibleActiveListHead: ChatListReturnHead?) -> Unit,
): ChatListNavigation {
    val latest =
        rememberUpdatedState(ChatListNavigation.Inputs(visibleItems, showArchived, advancedFolder, onOpenGroup))
    return remember(latest) { ChatListNavigation(latest) }
}

/** Live shell and search revisions that a deferred source tap must still own. */
internal data class SearchNavigationOwner(
    val shellGeneration: Long,
    val destinationRevision: Int,
    val searchRevision: Long,
    val conversationNavigationRevision: Long = 0L,
)

/** Resolves the latest source tap even when its chat title is still loading. */
internal class SearchMessageNavigation(
    private val scope: CoroutineScope,
    private val controller: ChatsController,
    private val appState: WhiteNoiseAppState,
    private val routeOwner: () -> SearchNavigationOwner?,
) {
    private var active = true
    private var request = 0L
    private var pendingOpen: Job? = null

    /** Opens a cached chat immediately or resolves it under the owner of the current search and shell route. */
    fun open(
        groupId: String,
        resultIsCurrent: () -> Boolean,
        cachedChat: (canonicalGroupId: String) -> ChatListItem?,
        onOpen: (ChatListItem) -> Unit,
    ) {
        val owner = captureTapOwner(resultIsCurrent) ?: return
        val canonical = canonicalChatListGroupId(groupId)
        val cached = cachedChat(canonical) ?: controller.chatItemForGroup(canonical)
        if (cached != null) {
            onOpen(cached)
        } else {
            openAfterLookup(canonical, owner, onOpen)
        }
    }

    /** Captures the same current search result and route that accepted this tap. */
    private fun captureTapOwner(resultIsCurrent: () -> Boolean): ChatListActionOwner? {
        val route = routeOwner()
        if (!active || route == null || !resultIsCurrent()) return null
        cancelPending()
        val tap = request
        return controller
            .captureChatListActionOwner { active && request == tap && routeOwner() == route && resultIsCurrent() }
            ?.takeIf(controller::chatListActionIsCurrent)
    }

    /** Dispatches a deferred tap only while its original result still owns the route. */
    private fun openAfterLookup(
        canonical: String,
        owner: ChatListActionOwner,
        onOpen: (ChatListItem) -> Unit,
    ) {
        pendingOpen =
            scope.launch {
                val item = controller.resolveChatForNavigation(canonical, owner)
                if (!controller.chatListActionIsCurrent(owner)) return@launch
                if (item != null) onOpen(item) else appState.present(R.string.toast_original_message_unavailable)
            }
    }

    /** A newer tap or media preview takes precedence over a held source lookup. */
    fun cancelPending() {
        request++
        pendingOpen?.cancel()
        pendingOpen = null
    }

    /** Retires the presentation and prevents captured callbacks from starting another lookup. */
    fun dispose() {
        active = false
        cancelPending()
    }
}

/** Retries a keyed navigation read when the retained chat-list membership changed under it. */
internal suspend fun ChatsController.resolveChatForNavigation(
    groupIdHex: String,
    owner: ChatListActionOwner,
): ChatListItem? {
    while (chatListActionIsCurrent(owner)) {
        val revision = materializedGroupsRevision
        val item = resolveChatListActionItem(groupIdHex, owner)
        if (item != null || revision == materializedGroupsRevision) return item
    }
    return null
}

/** Keeps one source action owner for the visible search dataset. */
@Composable
internal fun rememberSearchMessageNavigation(
    controller: ChatsController,
    appState: WhiteNoiseAppState,
    dataset: ChatListDatasetKey,
    resultQuery: Any?,
    routeOwner: () -> SearchNavigationOwner?,
): SearchMessageNavigation {
    val scope = rememberCoroutineScope()
    val currentRouteOwner by rememberUpdatedState(routeOwner)
    val navigation =
        remember(controller, appState, dataset, resultQuery) {
            SearchMessageNavigation(scope, controller, appState) { currentRouteOwner() }
        }
    DisposableEffect(navigation) { onDispose(navigation::dispose) }
    return navigation
}

/**
 * Holds the list head New Message returns against. It is separate from [ChatListNavigation] so the New Message
 * callback depends only on the visible rows, the folder flags and the held head, as the old local functions did,
 * and a change of the shell's open callback does not renew it.
 *
 * [rememberChatListNewChatFlowHead] keys the instance on every value it holds, the visible rows by instance.
 * [newChatFlowOriginHeadState] is remembered on the account and runtime generation, as it was as a local.
 */
internal class ChatListNewChatFlowHead(
    newChatFlowOriginHeadState: MutableState<ChatListReturnHead?>,
    private val visibleItems: List<ChatListItem>,
    private val showArchived: Boolean,
    private val advancedFolder: Boolean,
) {
    private var newChatFlowOriginHead by newChatFlowOriginHeadState

    private fun visibleReturnHead() = chatListVisibleReturnHead(visibleItems, showArchived, advancedFolder)

    /** Holds the visible head as New Message opens, while the list is still on screen. */
    fun captureNewChatFlowOriginHead() {
        newChatFlowOriginHead = visibleReturnHead()
    }

    /** The head a chat created through New Message returns against, preferring the one held when it opened. */
    fun newChatFlowReturnHead(): ChatListReturnHead? = newChatFlowOriginHead ?: visibleReturnHead()
}

@Composable
internal fun rememberChatListNewChatFlowHead(
    newChatFlowOriginHeadState: MutableState<ChatListReturnHead?>,
    visibleItems: List<ChatListItem>,
    showArchived: Boolean,
    advancedFolder: Boolean,
): ChatListNewChatFlowHead =
    remember(newChatFlowOriginHeadState, SameInstanceKey(visibleItems), showArchived, advancedFolder) {
        ChatListNewChatFlowHead(
            newChatFlowOriginHeadState = newChatFlowOriginHeadState,
            visibleItems = visibleItems,
            showArchived = showArchived,
            advancedFolder = advancedFolder,
        )
    }

/**
 * Remembers the list head held while New Message is open, on the keys it always used. Not saved: after process
 * death the open falls back to the current head.
 */
@Composable
internal fun rememberNewChatFlowOriginHead(
    accountRef: String?,
    runtimeGeneration: Int,
): MutableState<ChatListReturnHead?> =
    remember(accountRef, runtimeGeneration) {
        mutableStateOf<ChatListReturnHead?>(null)
    }
