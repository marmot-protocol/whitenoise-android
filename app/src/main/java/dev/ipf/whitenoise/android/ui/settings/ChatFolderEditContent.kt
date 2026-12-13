@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The form without any store access, so tests can render every draft. */
@Composable
@Suppress("LongParameterList")
internal fun ChatFolderEditContent(
    state: ChatFolderEditFormState,
    onUnreadOnlyChange: (Boolean) -> Unit,
    onIncludeMutedChange: (Boolean) -> Unit,
    onGroupsOnlyChange: (Boolean) -> Unit,
    onArchivedOnlyChange: (Boolean) -> Unit,
    onOpenManualChats: () -> Unit,
    onOpenPeople: () -> Unit,
    onOpenPreview: () -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onBack: () -> Unit,
    onUnreadMentionsOnlyChange: (Boolean) -> Unit,
    onDirectChatsOnlyChange: (Boolean) -> Unit,
    onPinnedOnlyChange: (Boolean) -> Unit,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onRulesChange: (SmartFolderFilter.Group) -> Unit,
    onShowWhenEmptyChange: (Boolean) -> Unit = {},
    onSortChange: (ChatFolderSort) -> Unit = {},
    onIncludeAllChange: (Boolean) -> Unit = {},
    onOpenExcluded: () -> Unit = {},
) {
    SettingsScaffold(
        title = stringResource(if (state.isNew) R.string.folder_new_title else R.string.folder_edit),
        onBack = onBack,
        modifier = Modifier.imePadding(),
        topBarActions = {
            // An existing folder saves as it is edited, so only a new folder has a Save action.
            if (state.isNew) ChatFolderSaveAction(state.canSave, onSave)
        },
    ) {
        FolderOverview(
            state,
            onOpenPreview,
            onOpenManualChats,
            onOpenExcluded,
            onDelete,
            onSortChange,
            onShowWhenEmptyChange,
        ) {
            SmartFolderRulePanel(
                state = SmartFolderPanelState(state.advancedRules, state.smartRoot, state.hasSimpleRules()),
                people = people,
                resolveKey = resolveKey,
                onChange = onRulesChange,
                onIncludeAll = { onIncludeAllChange(true) },
            ) {
                FolderIncludeAll(state.includeAll, onIncludeAllChange)
                LegacyFolderRuleControls(
                    state.keyword,
                    state.unreadOnly,
                    state.includeMuted,
                    state.groupsOnly,
                    state.archivedOnly,
                    state.unreadMentionsOnly,
                    state.directChatsOnly,
                    state.pinnedOnly,
                    state.peopleCount,
                    onUnreadOnlyChange,
                    onIncludeMutedChange,
                    onGroupsOnlyChange,
                    onArchivedOnlyChange,
                    onUnreadMentionsOnlyChange,
                    onDirectChatsOnlyChange,
                    onPinnedOnlyChange,
                    onOpenPeople,
                )
            }
        }
    }
}

/** Keeps disclosure state local so opening Filters or Sort cannot change the draft. */
@Composable
@Suppress("LongParameterList")
private fun FolderOverview(
    state: ChatFolderEditFormState,
    onOpenPreview: () -> Unit,
    onOpenManualChats: () -> Unit,
    onOpenExcluded: () -> Unit,
    onDelete: () -> Unit,
    onSortChange: (ChatFolderSort) -> Unit,
    onShowWhenEmptyChange: (Boolean) -> Unit,
    rules: @Composable () -> Unit,
) {
    var filtersOpen by rememberSaveable { mutableStateOf(false) }
    var sortOpen by rememberSaveable { mutableStateOf(false) }
    WhiteNoiseLazyColumn(
        modifier = Modifier.fillMaxSize().testTag(CHAT_FOLDER_EDIT_CONTENT_TAG),
        contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
    ) {
        item("name") { FolderIdentity(state) }
        item("preview") { FolderPreview(state.previewCount, onOpenPreview) }
        item("filters") {
            FolderDisclosure(
                title = stringResource(R.string.smart_folder_filters),
                summary = folderFilterSummary(state, filtersOpen),
                icon = R.drawable.ic_filter_list,
                tag = "folder.filters",
                expanded = filtersOpen,
                onClick = { filtersOpen = !filtersOpen },
                explanation = stringResource(R.string.folder_filters_help),
            )
        }
        if (filtersOpen) {
            item("rules") { rules() }
        }
        item("chats") { FolderChatsGroups(state, onOpenManualChats, onOpenExcluded) }
        item("sort") {
            SettingsSection(stringResource(R.string.appearance))
            FolderDisclosure(
                title = stringResource(R.string.folder_sort_title),
                summary = stringResource(folderSortLabel(state.sort)),
                icon = R.drawable.ic_sort,
                tag = "folder.sort",
                expanded = sortOpen,
                onClick = { sortOpen = !sortOpen },
                explanation = stringResource(R.string.folder_sort_hint),
            )
        }
        if (sortOpen) {
            item("choices") {
                FolderSortChoices(state.sort) {
                    sortOpen = false
                    onSortChange(it)
                }
            }
        }
        item("visibility") { FolderVisibility(state.showWhenEmpty, onShowWhenEmptyChange) }
        item("description") {
            Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin)) {
                folderDescription(state.description)
            }
        }
        if (!state.isNew) item("delete") { FolderDelete(state.canDelete, onDelete) }
    }
}

/** Keeps the editable name and any save error together at the top of the form. */
@Composable
private fun FolderIdentity(state: ChatFolderEditFormState) {
    Column(
        Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
    ) {
        WhiteNoiseTextField(
            state = state.name,
            emojiAction = true,
            modifier = Modifier.fillMaxWidth().testTag("folder.name"),
            label = { Text(stringResource(R.string.chat_folder_name)) },
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        state.error?.let { error ->
            Text(
                error,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** Offers deletion for an existing folder and delegates confirmation to its owner. */
@Composable
private fun FolderDelete(
    canDelete: Boolean,
    onDelete: () -> Unit,
) {
    Spacer(Modifier.height(WhiteNoiseSpacing.Section))
    SettingsGroup {
        row("delete") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.folder_delete_action),
                onClick = onDelete,
                modifier = Modifier.testTag("folder.delete"),
                explanation = stringResource(R.string.explanation_organize_folder_delete),
                enabled = canDelete,
                destructive = true,
                leading = {
                    SettingsLeadingIcon(R.drawable.ic_delete, tint = MaterialTheme.colorScheme.error)
                },
            )
        }
    }
}

/** Shows the current count among loaded chats and opens those same matches. */
@Composable
private fun FolderPreview(
    count: Int,
    onOpen: () -> Unit,
) {
    SettingsGroup {
        row("preview") { context ->
            SettingsLink(
                context = context,
                title = stringResource(R.string.folder_loaded_preview),
                value = pluralStringResource(R.plurals.chat_folder_chat_count, count, count),
                modifier = Modifier.testTag("folder.preview"),
                explanation = stringResource(R.string.explanation_organize_folder_preview),
                onClick = onOpen,
                leading = { SettingsLeadingIcon(R.drawable.ic_visibility) },
            )
        }
    }
}

/** Exposes the summary and expanded state on the same accessible row. */
@Composable
@Suppress("LongParameterList")
private fun FolderDisclosure(
    title: String,
    summary: String,
    icon: Int,
    tag: String,
    expanded: Boolean,
    onClick: () -> Unit,
    explanation: String,
) {
    val status =
        stringResource(if (expanded) R.string.smart_folder_quick_expanded else R.string.smart_folder_quick_collapsed)
    SettingsGroup {
        row(tag) { context ->
            SettingsLink(
                context = context,
                title = title,
                value = summary,
                modifier = Modifier.testTag(tag).semantics { stateDescription = status },
                explanation = explanation,
                onClick = onClick,
                leading = { SettingsLeadingIcon(icon) },
                trailing = { DisclosureChevron(expanded) },
            )
        }
    }
}

/** Edits the saved all-active scope without rewriting the other category switches. */
@Composable
private fun FolderIncludeAll(
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    SettingsGroup {
        row("all") { context ->
            SettingsSwitch(
                context,
                stringResource(R.string.folder_all_active),
                checked,
                onChange,
                modifier = Modifier.testTag("folder.includeAll"),
                explanation = stringResource(R.string.explanation_organize_folder_include_all),
                leading = { SettingsLeadingIcon(R.drawable.ic_forum) },
            )
        }
    }
}

/** Controls whether an empty folder remains in the folder list. */
@Composable
private fun FolderVisibility(
    showWhenEmpty: Boolean,
    onShowWhenEmptyChange: (Boolean) -> Unit,
) {
    SettingsGroup {
        row("showWhenEmpty") { context ->
            SettingsSwitch(
                context = context,
                title = stringResource(R.string.folder_show_when_empty),
                checked = showWhenEmpty,
                onCheckedChange = onShowWhenEmptyChange,
                modifier = Modifier.testTag("folder.showWhenEmpty"),
                explanation = stringResource(R.string.explanation_organize_folder_show_when_empty),
                leading = { SettingsLeadingIcon(R.drawable.ic_folder_open) },
            )
        }
    }
}

/** Shows the current sort as a single selection and reports the chosen order. */
@Composable
private fun FolderSortChoices(
    selected: ChatFolderSort,
    onSelect: (ChatFolderSort) -> Unit,
) {
    SettingsGroup {
        ChatFolderSort.entries.forEach { sort ->
            row(sort.name) { context ->
                SettingsChoice(
                    context = context,
                    title = stringResource(folderSortLabel(sort)),
                    selected = selected == sort,
                    onClick = { onSelect(sort) },
                    modifier = Modifier.testTag("folder.sort.${sort.name}"),
                    explanation = stringResource(folderSortExplanation(sort)),
                )
            }
        }
    }
    SettingsExplainer(stringResource(R.string.folder_sort_hint))
}
