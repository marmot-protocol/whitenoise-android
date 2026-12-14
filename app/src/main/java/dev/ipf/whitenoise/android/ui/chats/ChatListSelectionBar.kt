package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.BottomPanelSurface
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationFooter

/** Selection title and Close remain separate from the prototype's pinned bulk controls. */
@Suppress("FunctionNaming")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatListSelectionBar(onClose: () -> Unit) {
    TopAppBar(
        title = { Text(stringResource(R.string.chat_selection_title)) },
        navigationIcon = {
            IconButton(
                onClose,
                modifier = Modifier.testTag("chats.selection.close"),
            ) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.close)) }
        },
    )
}

/**
 * Direct bulk controls retain native eligibility and reject callbacks from a replaced selection. A non-null
 * [abandonLabel] adds the separate destructive abandonment (#3310), kept apart from Leave and local delete.
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun ChatListSelectionControls(
    count: Int,
    archiveAction: ChatListBulkArchiveAction,
    actionsEnabled: Boolean,
    allVisibleSelected: Boolean,
    showMarkRead: Boolean,
    showMarkUnread: Boolean,
    showMovePinnedUp: Boolean,
    showMovePinnedDown: Boolean,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
    onAddToFolder: () -> Unit,
    onMarkRead: () -> Unit,
    onMarkUnread: () -> Unit,
    onMovePinned: (Int) -> Unit,
    onSelectAll: () -> Unit,
    onDeselectAll: () -> Unit,
    isCurrent: () -> Boolean = { true },
    deleteLabel: String = stringResource(R.string.delete),
    leaveLabel: String? = null,
    onLeave: () -> Unit = {},
    abandonLabel: String? = null,
    onAbandon: () -> Unit = {},
    showMute: Boolean = false,
    showUnmute: Boolean = false,
    showPin: Boolean = false,
    showUnpin: Boolean = false,
    onSetMuted: (Boolean) -> Unit = {},
    onSetPinned: (Boolean) -> Unit = {},
    onAlternateArchive: (() -> Unit)? = null,
    onExcludeFromFolder: (() -> Unit)? = null,
    onDeleteLocal: (() -> Unit)? = null,
    showDelete: Boolean = true,
    showAddToFolder: Boolean = true,
) {
    var active by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { active = false } }

    /** An action runs only while the bar is active, enabled and still current. */
    fun canPerform(): Boolean = active && actionsEnabled && isCurrent()

    /** Runs [action] only while this selection bar still owns its callbacks. */
    fun perform(action: () -> Unit) {
        if (canPerform()) action()
    }
    val description = pluralStringResource(R.plurals.chat_list_selected_count, count, count)
    val selectAllLabel =
        stringResource(
            if (allVisibleSelected) R.string.chat_list_deselect_all else R.string.chat_list_select_all,
        )
    val archiveLabel =
        stringResource(
            if (archiveAction == ChatListBulkArchiveAction.Archive) R.string.archive else R.string.unarchive,
        )
    // The same rounded bottom panel as message selection; icon actions wrap as whole 48 dp targets.
    BottomPanelSurface(Modifier.floatingDictationFooter().navigationBarsPadding()) {
        FlowRow(
            Modifier
                .fillMaxWidth()
                .padding(4.dp)
                .testTag("chats.selectionControls")
                .semantics {
                    liveRegion = LiveRegionMode.Polite
                    contentDescription = description
                },
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            DirectSelectionAction(
                label = selectAllLabel,
                icon = if (allVisibleSelected) R.drawable.ic_deselect_all else R.drawable.ic_select_all,
                enabled = actionsEnabled,
                modifier = Modifier.testTag("chats.selectAllAction"),
                onClick = { perform(if (allVisibleSelected) onDeselectAll else onSelectAll) },
            )
            DirectSelectionAction(
                label = archiveLabel,
                icon =
                    if (archiveAction == ChatListBulkArchiveAction.Archive) {
                        R.drawable.ic_archive
                    } else {
                        R.drawable.ic_unarchive
                    },
                enabled = actionsEnabled,
                onClick = { perform(onArchive) },
            )
            if (showAddToFolder) {
                DirectSelectionAction(
                    label = stringResource(R.string.chat_list_action_add_to_folder),
                    icon = R.drawable.ic_folder_add,
                    enabled = actionsEnabled,
                    onClick = { perform(onAddToFolder) },
                )
            }
            if (showMarkRead) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_mark_read),
                    chatReadIcon(markRead = true),
                    actionsEnabled,
                ) {
                    perform(onMarkRead)
                }
            }
            if (showMarkUnread) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_mark_unread),
                    chatReadIcon(markRead = false),
                    actionsEnabled,
                ) {
                    perform(onMarkUnread)
                }
            }
            if (showMute) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_mute),
                    R.drawable.ic_notifications_off,
                    actionsEnabled,
                ) {
                    perform { onSetMuted(true) }
                }
            }
            if (showUnmute) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_unmute),
                    R.drawable.ic_settings_notifications,
                    actionsEnabled,
                ) {
                    perform { onSetMuted(false) }
                }
            }
            if (showPin) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_pin),
                    R.drawable.ic_push_pin,
                    actionsEnabled,
                ) {
                    perform { onSetPinned(true) }
                }
            }
            if (showUnpin) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_unpin),
                    R.drawable.ic_unpin,
                    actionsEnabled,
                ) {
                    perform { onSetPinned(false) }
                }
            }
            onAlternateArchive?.let { alternate ->
                DirectSelectionAction(
                    stringResource(
                        if (archiveAction == ChatListBulkArchiveAction.Archive) {
                            R.string.unarchive
                        } else {
                            R.string.archive
                        },
                    ),
                    if (archiveAction == ChatListBulkArchiveAction.Archive) {
                        R.drawable.ic_unarchive
                    } else {
                        R.drawable.ic_archive
                    },
                    actionsEnabled,
                ) { perform(alternate) }
            }
            onExcludeFromFolder?.let { exclude ->
                DirectSelectionAction(
                    stringResource(R.string.folder_exclude_chat),
                    R.drawable.ic_folder_remove,
                    actionsEnabled,
                ) {
                    perform(exclude)
                }
            }
            if (showMovePinnedUp) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_move_up),
                    R.drawable.ic_arrow_up,
                    actionsEnabled,
                ) {
                    perform { onMovePinned(-1) }
                }
            }
            if (showMovePinnedDown) {
                DirectSelectionAction(
                    stringResource(R.string.chat_row_action_move_down),
                    R.drawable.ic_arrow_down,
                    actionsEnabled,
                ) {
                    perform { onMovePinned(1) }
                }
            }
            SelectionDepartureActions(
                leaveLabel = leaveLabel,
                onLeave = { perform(onLeave) },
                onDeleteLocal = onDeleteLocal?.let { deleteLocal -> { perform(deleteLocal) } },
                showDelete = showDelete,
                deleteLabel = deleteLabel,
                onDelete = { perform(onDelete) },
                abandonLabel = abandonLabel,
                onAbandon = { perform(onAbandon) },
                actionsEnabled = actionsEnabled,
            )
        }
    }
}

@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun SelectionDepartureActions(
    leaveLabel: String?,
    onLeave: () -> Unit,
    onDeleteLocal: (() -> Unit)?,
    showDelete: Boolean,
    deleteLabel: String,
    onDelete: () -> Unit,
    abandonLabel: String?,
    onAbandon: () -> Unit,
    actionsEnabled: Boolean,
) {
    leaveLabel?.let { label ->
        DirectSelectionAction(
            label = label,
            icon = R.drawable.ic_logout,
            enabled = actionsEnabled,
            destructive = false,
            modifier = Modifier.testTag("chats.leaveGroupsAction"),
            onClick = onLeave,
        )
    }
    onDeleteLocal?.let { deleteLocal ->
        DirectSelectionAction(
            label = stringResource(R.string.delete_from_device),
            icon = R.drawable.ic_delete,
            enabled = actionsEnabled,
            destructive = true,
            onClick = deleteLocal,
        )
    }
    if (showDelete) {
        DirectSelectionAction(
            label = deleteLabel,
            icon =
                if (deleteLabel == stringResource(R.string.leave_and_delete)) {
                    R.drawable.ic_logout
                } else {
                    R.drawable.ic_delete
                },
            enabled = actionsEnabled,
            destructive = true,
            onClick = onDelete,
        )
    }
    abandonLabel?.let { label ->
        DirectSelectionAction(
            label = label,
            icon = R.drawable.ic_person_remove,
            enabled = actionsEnabled,
            destructive = true,
            onClick = onAbandon,
        )
    }
}

/** A localized tooltip and 48 dp target keep icon actions identifiable at compact widths. */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun DirectSelectionAction(
    label: String,
    @DrawableRes icon: Int,
    enabled: Boolean,
    destructive: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        if (destructive) {
            FilledTonalIconButton(
                onClick = onClick,
                enabled = enabled,
                modifier = modifier.size(48.dp),
                colors =
                    IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
            ) { Icon(painterResource(icon), contentDescription = label) }
        } else {
            IconButton(onClick = onClick, enabled = enabled, modifier = modifier.size(48.dp)) {
                Icon(painterResource(icon), contentDescription = label)
            }
        }
    }
}
