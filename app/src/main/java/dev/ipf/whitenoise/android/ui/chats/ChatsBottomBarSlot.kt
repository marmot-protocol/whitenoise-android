package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListBatchCommand
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.group.groupAbandonmentBatchLabel
import kotlinx.coroutines.launch

/** The chat screen's bottom bar: the selection actions while chats are selected, otherwise nothing. */
@Composable
@NonRestartableComposable
@Suppress("LongMethod", "CyclomaticComplexMethod")
internal fun ChatsBottomBarSlot(
    inputs: ChatListSelectionBarInputs,
    actions: ChatsScreenActions,
) {
    val appState = inputs.screen.appState
    val controller = inputs.screen.controller
    val stateBatch = inputs.screen.stateBatch
    val chatListActions = inputs.screen.chatListActions
    val visibleChatIds = inputs.screen.visibleChatIds
    val selectedFolder = inputs.screen.selectedFolder
    val groupTitleCopy = inputs.screen.groupTitleCopy
    val selectionMode = inputs.selection.selectionMode
    val selectedChatIds = inputs.selection.selectedChatIds
    val leavingAndDeleting = inputs.selection.leavingAndDeleting
    var pendingBulkDelete by inputs.selection.pendingBulkDelete
    var pendingLeaveAndDelete by inputs.selection.pendingLeaveAndDelete
    val selectedVisibleItems = inputs.selectedVisibleItems
    val selectionBeyondLoaded = inputs.selectionBeyondLoaded
    val selectionResolving = inputs.selectionResolving
    val resolvedCompleteSelection = inputs.resolvedCompleteSelection
    val selectionActions = inputs.selectionActions
    val bulkArchiveAction = inputs.bulkArchiveAction
    val completeSelectAllScope = inputs.completeSelectAllScope
    if (selectionMode) {
        val selectionAccount = appState.activeAccountRef
        val selectionRuntime = appState.runtimeGeneration
        val selectionIds = selectedChatIds.toSet()
        val leaveEligible =
            !selectionBeyondLoaded &&
                controller.accountRef != null &&
                selectedVisibleItems.offersBulkLeaveKeepHistory(appState.activeAccount?.accountIdHex)
        // The review names the acting account, so a selection with no bound account offers nothing. Direct
        // chats alone need no separate entry: Leave and delete already forgets them.
        val abandonableSelection =
            selectedVisibleItems
                .takeIf {
                    !selectionBeyondLoaded &&
                        controller.accountRef != null &&
                        it.any { item -> !item.isDm() } &&
                        it.offerLocalAbandonment()
                }?.map { it.isDm() }
        dev.ipf.whitenoise.android.ui.common.AdaptiveContent(
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        ) {
            ChatListSelectionControls(
                count = selectedChatIds.size,
                deleteLabel =
                    stringResource(
                        if (selectedVisibleItems.any { !it.isDm() }) {
                            R.string.leave_and_delete
                        } else {
                            R.string.delete_from_device
                        },
                    ),
                archiveAction = bulkArchiveAction,
                actionsEnabled =
                    !selectionResolving &&
                        !stateBatch.hasPendingBatch &&
                        !controller.chatListBatchInProgress &&
                        (selectedVisibleItems.isNotEmpty() || resolvedCompleteSelection != null) &&
                        selectedVisibleItems.none { it.group.groupIdHex in leavingAndDeleting },
                // Where MDK owns the complete view, Select all stays offered until that set is resolved.
                allVisibleSelected =
                    visibleChatIds.isNotEmpty() &&
                        selectedChatIds.containsAll(visibleChatIds) &&
                        (completeSelectAllScope == null || resolvedCompleteSelection != null),
                showMarkRead = selectionActions.showMarkRead,
                showMarkUnread = selectionActions.showMarkUnread,
                showMute = selectionActions.showMute,
                showUnmute = selectionActions.showUnmute,
                showPin = selectionActions.showPin,
                showUnpin = selectionActions.showUnpin,
                showMovePinnedUp = selectionActions.showMovePinned,
                showMovePinnedDown = selectionActions.showMovePinned,
                onSetMuted =
                    { stateBatch.start(if (it) ChatListBatchCommand.MUTE else ChatListBatchCommand.UNMUTE) },
                onSetPinned =
                    { stateBatch.start(if (it) ChatListBatchCommand.PIN else ChatListBatchCommand.UNPIN) },
                onArchive = {
                    stateBatch.start(
                        if (bulkArchiveAction ==
                            ChatListBulkArchiveAction.Archive
                        ) {
                            ChatListBatchCommand.ARCHIVE
                        } else {
                            ChatListBatchCommand.RESTORE
                        },
                    )
                },
                onAlternateArchive =
                    if (
                        selectionActions.showAlternateArchive
                    ) {
                        { stateBatch.start(ChatListBatchCommand.RESTORE) }
                    } else {
                        null
                    },
                onExcludeFromFolder =
                    selectedFolder?.takeIf { !selectionBeyondLoaded }?.let { folder ->
                        {
                            stateBatch.startFolderExclusion(folder.id)
                        }
                    },
                showDelete = !selectionBeyondLoaded,
                showAddToFolder = !selectionBeyondLoaded,
                leaveLabel =
                    leaveEligible.takeIf { it }?.let {
                        val eligibleCount =
                            selectedVisibleItems.count {
                                !it.isDm() &&
                                    it.bulkLeaveCaptureIneligibility(appState.activeAccount?.accountIdHex) == null
                            }
                        stringResource(
                            if (eligibleCount == 1) R.string.leave_group else R.string.chats_leave_groups_action,
                        )
                    },
                onLeave = {
                    if (selectedVisibleItems.none { it.group.groupIdHex in leavingAndDeleting }) {
                        captureBulkLeaveKeepHistory(selectedVisibleItems, controller, appState, groupTitleCopy)
                            ?.let { pendingLeaveAndDelete = it }
                    }
                },
                onDeleteLocal =
                    if (
                        !selectionBeyondLoaded &&
                        selectedVisibleItems.any { !it.isDm() } &&
                        selectedVisibleItems.any { it.actions?.canDeleteLocal == true }
                    ) {
                        {
                            pendingBulkDelete =
                                PendingLocalChatDelete.capture(
                                    selectedVisibleItems,
                                    controller,
                                    appState,
                                    requireNativeEligibility = true,
                                )
                        }
                    } else {
                        null
                    },
                onDelete = {
                    if (selectedVisibleItems.any { it.group.groupIdHex in leavingAndDeleting }) {
                        return@ChatListSelectionControls
                    }
                    pendingLeaveAndDelete =
                        selectedVisibleItems
                            .takeIf { it.isNotEmpty() }
                            ?.let { PendingChatDeparture(it, controller, appState, groupTitleCopy) }
                },
                // #3310: bulk abandonment, only when every selected chat offers it, through the same
                // captured owner, busy set and batch dialog as Leave and delete.
                abandonLabel = abandonableSelection?.let { stringResource(groupAbandonmentBatchLabel(it)) },
                onAbandon = {
                    if (selectedVisibleItems.any { it.group.groupIdHex in leavingAndDeleting }) {
                        return@ChatListSelectionControls
                    }
                    val selected = selectedVisibleItems
                    if (controller.accountRef != null && selected.offerLocalAbandonment()) {
                        pendingLeaveAndDelete =
                            PendingChatDeparture(selected, controller, appState, groupTitleCopy, abandon = true)
                    }
                },
                onAddToFolder = {
                    chatListActions.openFolderPicker(selectedVisibleItems)
                },
                onMarkRead = { stateBatch.start(ChatListBatchCommand.READ) },
                onMarkUnread = { stateBatch.start(ChatListBatchCommand.UNREAD) },
                onMovePinned = { delta -> chatListActions.movePinnedChats(selectedChatIds.toSet(), delta) },
                onSelectAll = {
                    selectedChatIds.addAll(selectAllVisibleChats(visibleChatIds))
                    startCompleteSelectAll(inputs)
                },
                onDeselectAll = { actions.clearChatSelection() },
                isCurrent = {
                    val sameOwner =
                        selectionAccount != null &&
                            appState.activeAccountRef == selectionAccount &&
                            appState.runtimeGeneration == selectionRuntime
                    val available =
                        !appState.signOutInProgress &&
                            !appState.wipeInProgress &&
                            appState.retainedAccountReactivationRef == null
                    val sameSelection = selectionIds.isNotEmpty() && selectedChatIds.toSet() == selectionIds
                    sameOwner && available && sameSelection
                },
            )
        }
    }
}

/** #2925: extend Select all past the loaded window to MDK's complete view where it owns membership. */
private fun startCompleteSelectAll(inputs: ChatListSelectionBarInputs) {
    val target = inputs.completeSelectAllScope ?: return
    val controller = inputs.screen.controller
    val listInputs = inputs.screen.chatListActions.currentInputs()
    val actionScope = listInputs.actionScope
    val owner = controller.captureChatListActionOwner { actionScope.get() } ?: return
    val selectedChatIds = inputs.selection.selectedChatIds
    var completeSelection by inputs.selection.completeSelection
    val pending = ChatListCompleteSelection(target, resolved = false)
    val loadedIds = inputs.screen.visibleChatIds
    completeSelection = pending
    inputs.scope.launch {
        val ids =
            runCatchingCancellable {
                resolveCompleteChatListIds { controller.completeChatListIds(target, owner) }
            }.getOrNull()
        if (completeSelection !== pending) return@launch
        if (ids != null && controller.chatListActionIsCurrent(owner)) {
            selectedChatIds.addAll(mergeCompleteChatListIds(ids, loadedIds))
            completeSelection = pending.copy(resolved = true)
        } else {
            completeSelection = null
            if (controller.chatListActionIsCurrent(owner)) {
                inputs.screen.appState.presentTransient(
                    inputs.resources.getString(R.string.toast_chat_list_select_all_loaded_only),
                    kind = TransientNoticeKind.Information,
                )
            }
        }
    }
}
