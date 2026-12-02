package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.SwipeAction

/**
 * One chat-list row as the chat screen lays it out: swipe actions around the row and its context menu.
 *
 * It runs inside the screen's row content lambda, so it keeps recomposing with it and reads the screen's state where
 * it uses it.
 */
@Composable
@NonRestartableComposable
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
internal fun LazyItemScope.ChatListRowContent(
    item: ChatListItem,
    targetIndex: Int,
    inputs: ChatListRowInputs,
    actions: ChatsScreenActions,
) {
    val appState = inputs.screen.appState
    val controller = inputs.screen.controller
    val chatListActions = inputs.screen.chatListActions
    val actionScope = inputs.screen.actionScope
    val visibleChatIds = inputs.screen.visibleChatIds
    val selectedFolder = inputs.screen.selectedFolder
    val groupTitleCopy = inputs.screen.groupTitleCopy
    val selectionMode = inputs.selection.selectionMode
    val selectedChatIds = inputs.selection.selectedChatIds
    val leavingAndDeleting = inputs.selection.leavingAndDeleting
    var completeSelection by inputs.selection.completeSelection
    var pendingBulkDelete by inputs.selection.pendingBulkDelete
    var pendingLeaveAndDelete by inputs.selection.pendingLeaveAndDelete
    var pendingAbandonment by inputs.selection.pendingAbandonment
    val searchActive = inputs.searchActive
    val rowPlacementDurationMillis = inputs.rowPlacementDurationMillis
    val chatListInteractionsEnabled = inputs.chatListInteractionsEnabled
    val actionMenuOwner = inputs.actionMenuOwner
    var actionSheetChatId by inputs.actionSheetChatId
    val chatDragSelection = inputs.chatDragSelection
    val chatDragInputs = inputs.chatDragInputs
    val chatNavigation = inputs.chatNavigation
    val searchViewport = inputs.searchViewport
    val rowId = actions.visibleRowIdOf(item)
    Box(
        modifier =
            if (searchActive) {
                Modifier
            } else {
                chatListRowMotion(targetIndex, rowPlacementDurationMillis)
            },
    ) {
        val menuAccount = appState.activeAccountRef
        val menuRuntime = appState.runtimeGeneration
        val menuToken = actionMenuOwner.token
        val heldMenuToken = remember(actionMenuOwner, rowId) { arrayOfNulls<Any>(2) }
        val menuAnchorActive = remember(actionMenuOwner, rowId) { mutableStateOf(true) }
        DisposableEffect(actionMenuOwner, rowId) {
            onDispose {
                menuAnchorActive.value = false
                heldMenuToken[0] = null
                heldMenuToken[1] = null
            }
        }

        /**
         * Admits navigation and menu commands only while the measured row and account scope remain current.
         */
        fun menuActionsCurrent(): Boolean {
            val ownsAccount =
                menuAccount != null &&
                    appState.activeAccountRef == menuAccount &&
                    appState.runtimeGeneration == menuRuntime
            val available = ownsAccount && !appState.signOutInProgress && !appState.wipeInProgress
            return actionMenuOwner.isActive && menuAnchorActive.value && available
        }
        DisposableEffect(actionMenuOwner, menuToken, rowId) {
            onDispose {
                if (actionMenuOwner.isCurrent(menuToken) && actionSheetChatId == rowId) {
                    actionSheetChatId = null
                    actionMenuOwner.dismiss(menuToken)
                }
            }
        }
        val swipeSettings = appState.swipePreferences.state
        val swipeEnabled =
            chatListInteractionsEnabled &&
                !selectionMode &&
                chatDragSelection.dragAnchorChatId == null &&
                actionSheetChatId == null
        val latestSwipeAdmission by rememberUpdatedState<() -> Boolean> {
            val visible = rowId in visibleChatIds && item.group.groupIdHex !in leavingAndDeleting
            menuActionsCurrent() && swipeEnabled && visible && appState.swipePreferences.state == swipeSettings
        }
        ChatSwipeActions(
            owner = rememberOwner(controller, rowId, menuAccount, menuRuntime, item.actions, item.projection),
            settings = swipeSettings,
            enabled = swipeEnabled,
            leftAllowed = chatSwipeAllowed(swipeSettings.chatLeft, item, appState.activeAccount?.accountIdHex),
            rightAllowed =
                chatSwipeAllowed(swipeSettings.chatRight, item, appState.activeAccount?.accountIdHex),
            hasUnread = item.effectiveHasUnread(appState.activeAccount?.accountIdHex),
            isMuted = item.engineMuted(),
            isPinned = item.pinned(),
            onCommit = { action ->
                val owner =
                    controller.captureChatListActionOwner {
                        actionScope.get() && latestSwipeAdmission()
                    }
                if (owner != null && menuActionsCurrent()) {
                    // The action below keeps this commit's list values across the native row lookup, as before.
                    val commitInputs = chatListActions.currentInputs()
                    appState.launchMutation {
                        val current = controller.resolveChatListActionItem(item.group.groupIdHex, owner)
                        val gestureCurrent =
                            menuActionsCurrent() &&
                                !selectionMode &&
                                appState.swipePreferences.state == swipeSettings
                        val targetVisible =
                            rowId in visibleChatIds && item.group.groupIdHex !in leavingAndDeleting
                        val admitted = current != null && gestureCurrent && targetVisible
                        if (admitted &&
                            current != null &&
                            chatSwipeAllowed(action, current, appState.activeAccount?.accountIdHex)
                        ) {
                            val markUnread = !current.effectiveHasUnread(appState.activeAccount?.accountIdHex)
                            when (action) {
                                SwipeAction.ReadUnread ->
                                    chatListActions.markChatRead(
                                        current,
                                        unread = markUnread,
                                        resolvedOwner = owner,
                                        inputs = commitInputs,
                                    )
                                SwipeAction.MuteUnmute ->
                                    chatListActions.toggleChatMute(
                                        current,
                                        current.engineMuted(),
                                        owner,
                                        commitInputs,
                                    )
                                SwipeAction.PinUnpin ->
                                    chatListActions.toggleChatPin(current, owner, commitInputs)
                                else -> Unit
                            }
                        }
                    }
                }
            },
        ) {
            ChatListRow(
                item = item,
                appState = appState,
                accountRef = controller.boundAccountRef,
                isMuted = item.engineMuted(),
                interactionsEnabled = chatListInteractionsEnabled,
                selectionMode = selectionMode,
                selected = rowId in selectedChatIds,
                menuHighlighted = actionSheetChatId == rowId,
                onActionsHeldChange = { held ->
                    if (held && menuActionsCurrent()) {
                        heldMenuToken[0] = actionMenuOwner.open(held = true)
                        heldMenuToken[1] = heldMenuToken[0]
                        actionSheetChatId = rowId
                    } else {
                        actionMenuOwner.release(heldMenuToken[0])
                        heldMenuToken[0] = null
                    }
                },
                onOpen = {
                    if (menuActionsCurrent()) {
                        if (searchActive) actions.recordOpenedSearch(GlobalSearchRecent.Chat(item.group.groupIdHex))
                        searchViewport?.selection?.selected = GlobalSearchSelectedResult()
                        chatNavigation.openGroupFromVisibleList(item, null, false)
                    }
                },
                onOpenProfile = { npub ->
                    if (menuActionsCurrent()) actions.presentVisibleListProfile(npub)
                },
                onOpenActions = { touchX ->
                    if (menuActionsCurrent()) {
                        val held = heldMenuToken[0].takeIf { actionSheetChatId == rowId }
                        actionMenuOwner.openAt(touchX, held)
                        actionSheetChatId = rowId
                    }
                },
                onDragSelectionStart = { pointerWindowY ->
                    if (menuActionsCurrent() && actionMenuOwner.isLatest(heldMenuToken[1])) {
                        actionSheetChatId = null
                        actionMenuOwner.dismiss(heldMenuToken[1])
                        chatDragSelection.startChatDrag(rowId, pointerWindowY)
                    }
                },
                onDragSelection = { pointerWindowY ->
                    if (menuActionsCurrent() && actionMenuOwner.isLatest(heldMenuToken[1])) {
                        chatDragSelection.moveChatDragPointer(pointerWindowY)
                        chatDragSelection.updateChatDragSelection(pointerWindowY, chatDragInputs)
                    } else {
                        false
                    }
                },
                onDragSelectionEnd = {
                    if (menuActionsCurrent() && actionMenuOwner.isLatest(heldMenuToken[1])) {
                        chatDragSelection.finishChatDrag(clearSelection = false)
                    }
                    heldMenuToken[1] = null
                },
                onDragSelectionCancel = {
                    if (menuActionsCurrent() && actionMenuOwner.isLatest(heldMenuToken[1])) {
                        actionSheetChatId = null
                        actionMenuOwner.dismiss(heldMenuToken[1])
                        chatDragSelection.finishChatDrag(clearSelection = true)
                    }
                    heldMenuToken[1] = null
                },
                rangeDragActive = chatDragSelection.dragAnchorChatId == rowId,
                onToggleSelection = {
                    if (menuActionsCurrent()) {
                        // A row choice made while Select all resolves supersedes that pending read.
                        if (completeSelection?.resolved == false) completeSelection = null
                        val updated = toggleChatListSelection(selectedChatIds, rowId)
                        selectedChatIds.clear()
                        selectedChatIds.addAll(updated)
                    }
                },
            )
        }
        if (!rememberChatContextMenuMounted(menuToken, actionSheetChatId == rowId)) return@Box
        Box(Modifier.matchParentSize().padding(horizontal = 8.dp)) {
            val muted = item.engineMuted()
            val pinnedIndex = actions.pinnedIndexOf(item)
            key(menuToken) {
                ChatContextMenu(
                    hasUnread = item.effectiveHasUnread(appState.activeAccount?.accountIdHex),
                    canMarkUnread = !item.removedFromGroup(appState.activeAccount?.accountIdHex),
                    archived = item.group.archived,
                    muted = muted,
                    pinned = item.pinned(),
                    showPinToggle = !item.group.archived,
                    showMovePinnedUp = (pinnedIndex ?: 0) > 0,
                    // Pins below the loaded window still count; a move at the true end leaves the row in place.
                    showMovePinnedDown = pinnedIndex != null,
                    onMarkRead = { chatListActions.markChatRead(item, unread = false) },
                    onMarkUnread = { chatListActions.markChatRead(item, unread = true) },
                    onAddToFolder = { chatListActions.openFolderPicker(listOf(item)) },
                    onExcludeFromFolder =
                        selectedFolder?.let { folder ->
                            {
                                // The menu admits the action before dismissing its token.
                                if (menuActionsCurrent() && menuAccount != null) {
                                    appState.chatFolderPreferences.excludeChat(
                                        menuAccount,
                                        folder.id,
                                        item.group.groupIdHex,
                                    )
                                }
                            }
                        },
                    onArchiveToggle = {
                        chatListActions.archiveChats(listOf(item), archive = !item.group.archived)
                    },
                    onMuteToggle = { chatListActions.toggleChatMute(item, muted) },
                    onPinToggle = { chatListActions.toggleChatPin(item) },
                    onMovePinned = { delta -> chatListActions.movePinnedChat(item, delta) },
                    onSelect = {
                        actions.clearChatSelection()
                        selectedChatIds.addAll(enterChatListSelection(actions.visibleRowIdOf(item)))
                    },
                    onDelete = {
                        pendingBulkDelete = PendingLocalChatDelete.capture(listOf(item), controller, appState)
                    },
                    onLeaveAndDelete =
                        if (!item.isDm() &&
                            !item.group.leaveRequestPending &&
                            item.projection?.leaveRequestPending != true
                        ) {
                            {
                                pendingLeaveAndDelete =
                                    PendingChatDeparture(listOf(item), controller, appState, groupTitleCopy)
                            }
                        } else {
                            null
                        },
                    onAbandon =
                        ChatAbandonMenuAction(item.isDm()) {
                            pendingAbandonment =
                                PendingChatAbandonment.capture(item, controller, appState, groupTitleCopy)
                        }.takeIf { item.isDm() && item.offersLocalAbandonment() },
                    historyDeleteBlocked = item.offersLocalAbandonment(),
                    onDismiss = {
                        if (actionMenuOwner.isCurrent(menuToken) && actionSheetChatId == rowId) {
                            actionSheetChatId = null
                            actionMenuOwner.dismiss(menuToken)
                        }
                    },
                    expanded = actionSheetChatId == rowId,
                    touchX = actionMenuOwner.touchX,
                    focusable = !actionMenuOwner.pointerHeld,
                    modifier = Modifier.testTag("chat.menu.$rowId"),
                    canRunAction = {
                        val ownsMenu = actionSheetChatId == rowId && rowId in visibleChatIds
                        ownsMenu &&
                            item.group.groupIdHex !in leavingAndDeleting &&
                            actionMenuOwner.isCurrent(menuToken) &&
                            menuActionsCurrent()
                    },
                    actions = item.actions,
                )
            }
        }
    }
}

/** Skips unopened rows while retaining the opened menu's exit transition for the same token. */
@Composable
private fun rememberChatContextMenuMounted(
    token: Any?,
    expanded: Boolean,
): Boolean {
    var mounted by remember(token) { mutableStateOf(false) }
    if (expanded && !mounted) {
        SideEffect { mounted = true }
    }
    return expanded || mounted
}
