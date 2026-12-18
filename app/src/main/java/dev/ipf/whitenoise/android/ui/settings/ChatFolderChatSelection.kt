package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/** Keep the editor’s people list, search context and account-bound key resolver together. */
internal class FolderPeople(
    val rows: List<WhiteNoisePickerItem>,
    val appState: WhiteNoiseAppState? = null,
    val resolveKey: suspend (String) -> String?,
)

/** The rows each folder picker lists. */
internal class ChatFolderPickerRows(
    val people: List<WhiteNoisePickerItem>,
    val preview: List<WhiteNoisePickerItem>,
    val chats: List<WhiteNoisePickerItem>,
    val excluded: List<WhiteNoisePickerItem>,
)

/** The checked ids each folder picker shows. */
internal class ChatFolderPickerSelection(
    val people: Set<String>,
    val chats: Set<String>,
    excludedRows: List<WhiteNoisePickerItem>,
) {
    val excluded: Set<String> = excludedRows.mapTo(HashSet()) { it.id }
}

/**
 * Excluded chats as picker rows. Only loaded chats resolve to a title; an exclusion whose chat is not loaded
 * (it may still exist outside the loaded windows, or be gone) is listed with [unavailableTitle] so it can
 * still be lifted.
 */
@Composable
internal fun excludedPickerRows(
    chatRows: List<WhiteNoisePickerItem>,
    excludedIds: Set<String>,
    unavailableTitle: String,
): List<WhiteNoisePickerItem> =
    remember(chatRows, excludedIds, unavailableTitle) {
        val known = chatRows.filter { it.id.lowercase(Locale.ROOT) in excludedIds }
        val knownIds = known.mapTo(HashSet()) { it.id.lowercase(Locale.ROOT) }
        known + (excludedIds - knownIds).sorted().map { WhiteNoisePickerItem(id = it, title = unavailableTitle) }
    }

/** The folder editor's picker sheet for [mode]. Restoring an excluded chat applies at once, not with the draft. */
@Composable
@Suppress("FunctionNaming", "LongParameterList", "CyclomaticComplexMethod")
internal fun ChatFolderChatSelection(
    mode: FolderPicker,
    rows: ChatFolderPickerRows,
    selection: ChatFolderPickerSelection,
    onToggle: (String) -> Unit,
    onRestore: (String) -> Unit,
    onDismiss: () -> Unit,
    appState: WhiteNoiseAppState,
) {
    WhiteNoiseEntityPickerSheet(
        title =
            stringResource(
                when (mode) {
                    FolderPicker.People -> R.string.chat_folder_people
                    FolderPicker.Preview -> R.string.folder_preview
                    FolderPicker.Chats -> R.string.folder_included_chats
                    FolderPicker.Excluded -> R.string.folder_excluded_chats
                },
            ),
        description =
            when (mode) {
                FolderPicker.Chats -> stringResource(R.string.folder_manual_hint)
                FolderPicker.Excluded -> stringResource(R.string.folder_excluded_hint)
                else -> null
            },
        items =
            when (mode) {
                FolderPicker.People ->
                    remember(rows.people, selection.people) {
                        peopleConditionRows(rows.people, selection.people.toList())
                    }
                FolderPicker.Preview -> rows.preview
                FolderPicker.Chats -> rows.chats
                FolderPicker.Excluded -> rows.excluded
            },
        onDismiss = onDismiss,
        onSelect =
            when (mode) {
                FolderPicker.Preview -> null
                FolderPicker.Excluded -> onRestore
                else -> onToggle
            },
        selectedIds =
            when (mode) {
                FolderPicker.People -> selection.people
                FolderPicker.Excluded -> selection.excluded
                else -> selection.chats
            },
        multiple = true,
        onDone = onDismiss,
        searchTag = "folder.pickerSearch",
        rowTagPrefix = "folder.choice",
        appState = appState,
    )
}

/** The editor row that opens the folder's excluded chats; absent while nothing is excluded. */
@Composable
@Suppress("FunctionNaming")
internal fun ExcludedChatsGroup(
    count: Int,
    onOpen: () -> Unit,
) {
    if (count <= 0) return
    SettingsGroup {
        linkRow(
            "excluded",
            R.string.folder_excluded_chats,
            onOpen,
            iconRes = R.drawable.ic_block,
            explanationRes = R.string.folder_excluded_hint,
            value = { count.toString() },
            modifier = Modifier.testTag("folder.excludedChats"),
        )
    }
}

/** The included-chats link plus the excluded-chats link of the folder editor. */
@Composable
@Suppress("FunctionNaming")
internal fun FolderChatsGroups(
    state: ChatFolderEditFormState,
    onOpenManualChats: () -> Unit,
    onOpenExcluded: () -> Unit,
) {
    SettingsGroup {
        row("chats") { context ->
            SettingsLink(
                context = context,
                title = stringResource(R.string.smart_folder_always_include),
                onClick = onOpenManualChats,
                value = state.manualChatCount.toString(),
                modifier = Modifier.testTag("folder.includedChats"),
                explanation = stringResource(R.string.explanation_organize_folder_included_chats),
                leading = { SettingsLeadingIcon(R.drawable.ic_playlist_add_check) },
            )
        }
    }
    ExcludedChatsGroup(state.excludedChatCount, onOpenExcluded)
}
