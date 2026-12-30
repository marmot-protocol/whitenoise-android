package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseEntityPickerSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import java.util.Locale

/**
 * Keep the editor’s people list, search context and account-bound key resolver together. [rows] come from the
 * loaded chats; [all] adds everyone else while a people list is open.
 */
internal class FolderPeople(
    val rows: List<WhiteNoisePickerItem>,
    val appState: WhiteNoiseAppState? = null,
    val resolveKey: suspend (String) -> String?,
) {
    /** People from all of the account's chats, read while the caller is on screen; [rows] without an app state. */
    @Composable
    fun all(): List<WhiteNoisePickerItem> =
        if (appState == null) {
            rows
        } else {
            rememberSettingsPeople(appState, rememberAllAccountChats(appState))
        }

    /** [rows] and a named row for each of [keys] outside the loaded chats, so a rule shows who it is about. */
    fun named(keys: Collection<String>): List<WhiteNoisePickerItem> =
        if (appState == null) {
            rows
        } else {
            withSavedPeople(rows, keys, appState::displayName)
        }
}

/** Every account a People condition anywhere in this rule names. */
internal fun SmartFolderFilter.participants(): Set<String> =
    when (this) {
        is SmartFolderFilter.Group -> children.flatMapTo(LinkedHashSet()) { it.participants() }
        is SmartFolderFilter.Condition -> if (field == FolderField.PARTICIPANTS) values else emptySet()
    }

/** The checked ids of the folder's people and chat pickers. */
internal class ChatFolderPickerSelection(
    val people: Set<String>,
    val chats: Set<String>,
)

/** The rows of the open folder picker. Only an open people or chat list reads the account's older chats. */
@Composable
internal fun rememberChatFolderPickerRows(
    mode: FolderPicker,
    appState: WhiteNoiseAppState,
    selectedPeople: Set<String>,
    preview: List<WhiteNoisePickerItem>,
    excludedIds: Set<String>,
): List<WhiteNoisePickerItem> =
    when (mode) {
        FolderPicker.People -> {
            val known = rememberSettingsPeople(appState, rememberAllAccountChats(appState))
            remember(known, selectedPeople) { peopleConditionRows(known, selectedPeople.toList()) }
        }
        FolderPicker.Preview -> preview
        FolderPicker.Chats -> rememberChatPickerRows(appState, rememberAllAccountChats(appState))
        FolderPicker.Excluded ->
            excludedPickerRows(
                chatRows = rememberChatPickerRows(appState, rememberAllAccountChats(appState)),
                excludedIds = excludedIds,
                unavailableTitle = stringResource(R.string.folder_excluded_unavailable_chat),
            )
    }

/**
 * Excluded chats as picker rows. An exclusion whose chat is not in [chatRows] (it may be gone, or its row could
 * not be read) is listed with [unavailableTitle] so it can still be lifted.
 */
@Composable
private fun excludedPickerRows(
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
@Suppress("CyclomaticComplexMethod")
internal fun ChatFolderChatSelection(
    mode: FolderPicker,
    rows: List<WhiteNoisePickerItem>,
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
        items = rows,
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
                FolderPicker.Excluded -> rows.mapTo(HashSet()) { it.id }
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
