package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter

/** Describe existing rules without changing their representation or exposing participant keys. */
@Composable
internal fun folderFilterSummary(
    state: ChatFolderEditFormState,
    expanded: Boolean,
): String {
    val root = state.smartRoot
    return when {
        !state.advancedRules -> simpleFilterSummary(state)
        root == null -> stringResource(R.string.smart_folder_invalid)
        root.children.isEmpty() -> stringResource(R.string.folder_manual_only)
        !remember(root) { SmartFolderCodec.valid(root) } -> stringResource(R.string.smart_folder_empty_group)
        expanded -> ""
        remember(root) { root.supportsQuickFilters() } -> quickSummary(root)
        else -> groupSummary(root)
    }
}

/** Lists active conditions in a stable order even if the user re-added one. */
@Composable
private fun quickSummary(root: SmartFolderFilter.Group): String {
    val labels = mutableListOf<String>()
    quickFolderFields.forEach { field ->
        root.quickMode(field)?.let { mode -> labels.add(stringResource(quickFilterLabel(field, mode))) }
    }
    val accepted = stringResource(R.string.smart_folder_accepted)
    when (root.quickMode(FolderField.ACCEPTED)) {
        FolderMode.PRESENT -> labels.add(accepted)
        FolderMode.NONE -> labels.add(stringResource(R.string.smart_folder_not_summary, accepted))
        else -> Unit
    }
    return labels.joinToString(" · ")
}

/** Shows the preset name or the outer match mode and its immediate child count. */
@Composable
private fun groupSummary(root: SmartFolderFilter.Group): String {
    remember(root) { presetTitle(root) }?.let { return stringResource(it) }
    val size = root.children.size
    val summary =
        stringResource(
            R.string.smart_folder_group_summary,
            stringResource(if (root.all) R.string.smart_folder_all else R.string.smart_folder_any),
            pluralStringResource(R.plurals.smart_folder_group_items, size, size),
        )
    return if (root.not) stringResource(R.string.smart_folder_not_summary, summary) else summary
}

/** Protects saved legacy settings from replacement even if they select no chats. */
internal fun ChatFolderEditFormState.hasSimpleRules(): Boolean =
    includeAll ||
        unreadOnly ||
        unreadMentionsOnly ||
        pinnedOnly ||
        groupsOnly ||
        directChatsOnly ||
        archivedOnly ||
        includeMuted ||
        peopleCount > 0 ||
        keyword.text.isNotBlank()

/** Includes the muted-chat setting only when the legacy rule selects chats. */
@Composable
private fun simpleFilterSummary(state: ChatFolderEditFormState): String {
    val labels = mutableListOf<String>()
    if (state.unreadOnly) labels.add(stringResource(R.string.smart_folder_quick_unread))
    if (state.unreadMentionsOnly) labels.add(stringResource(R.string.smart_folder_mentions))
    if (state.groupsOnly) labels.add(stringResource(R.string.smart_folder_chat_group))
    if (state.directChatsOnly) labels.add(stringResource(R.string.smart_folder_direct))
    if (state.pinnedOnly) labels.add(stringResource(R.string.smart_folder_pinned))
    if (state.archivedOnly) labels.add(stringResource(R.string.smart_folder_archived))
    if (state.peopleCount > 0) labels.add(stringResource(R.string.chat_folder_people))
    if (state.keyword.text.isNotBlank()) labels.add(stringResource(R.string.smart_folder_keyword))
    if (labels.isEmpty() && state.includeAll) labels.add(stringResource(R.string.folder_all_active))
    if (labels.isNotEmpty() && state.includeMuted) labels.add(stringResource(R.string.chat_folder_include_muted))
    return if (labels.isEmpty()) stringResource(R.string.folder_manual_only) else labels.joinToString(" · ")
}

/** A concise description of a saved [mode] for the folder overview. */
internal fun quickFilterLabel(
    field: FolderField,
    mode: FolderMode,
): Int {
    val labels =
        when (field) {
            FolderField.UNREAD -> R.string.smart_folder_quick_unread to R.string.smart_folder_no_unread
            FolderField.MENTIONS -> R.string.smart_folder_has_mentions to R.string.smart_folder_no_mentions
            FolderField.DRAFT -> R.string.smart_folder_has_draft to R.string.smart_folder_no_draft
            FolderField.MUTED -> R.string.smart_folder_muted to R.string.smart_folder_quick_not_muted
            FolderField.PINNED -> R.string.smart_folder_pinned to R.string.smart_folder_quick_not_pinned
            FolderField.ARCHIVED -> R.string.smart_folder_archived to R.string.smart_folder_quick_not_archived
            else -> R.string.smart_folder_direct to R.string.smart_folder_chat_group
        }
    val firstMode =
        when (field) {
            FolderField.UNREAD, FolderField.MENTIONS, FolderField.DRAFT,
            FolderField.MUTED, FolderField.PINNED, FolderField.ARCHIVED,
            -> FolderMode.PRESENT
            else -> FolderMode.DIRECT
        }
    return if (mode == firstMode) labels.first else labels.second
}
