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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatFolderSort
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The form without any store access, so tests can render every draft. */
@Composable
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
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
    rulesContent: (@Composable () -> Unit)? = null,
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
        WhiteNoiseLazyColumn(
            modifier = Modifier.fillMaxSize().testTag(CHAT_FOLDER_EDIT_CONTENT_TAG),
            contentPadding = PaddingValues(bottom = WhiteNoiseSpacing.Section),
        ) {
            item {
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
            if (!state.advancedRules) {
                item {
                    SettingsGroup {
                        row("all") { context ->
                            SettingsSwitch(
                                context,
                                stringResource(R.string.folder_all_active),
                                state.includeAll,
                                onIncludeAllChange,
                                modifier = Modifier.testTag("folder.includeAll"),
                                explanation = stringResource(R.string.explanation_organize_folder_include_all),
                                leading = { SettingsLeadingIcon(R.drawable.ic_forum) },
                            )
                        }
                    }
                }
            }
            item {
                FolderChatsGroups(state, rulesContent != null, onOpenManualChats, onOpenExcluded)
                if (rulesContent == null) SettingsExplainer(stringResource(R.string.folder_manual_hint))
            }
            if (rulesContent != null) {
                item { rulesContent() }
            } else {
                item {
                    SettingsSection(stringResource(R.string.folder_rules))
                    SettingsGroup {
                        row("people") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.chat_folder_people),
                                onClick = onOpenPeople,
                                value = state.peopleCount.toString(),
                                explanation = stringResource(R.string.explanation_organize_folder_people),
                                leading = { SettingsLeadingIcon(R.drawable.ic_person) },
                            )
                        }
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin)) {
                        WhiteNoiseTextField(
                            state = state.keyword,
                            modifier = Modifier.fillMaxWidth().testTag("folder.keyword"),
                            label = { Text(stringResource(R.string.chat_folder_keyword_label)) },
                            supportingText = { Text(stringResource(R.string.folder_keyword_hint)) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                        )
                    }
                }
                item {
                    SettingsGroup {
                        row("unread") { context ->
                            val title = stringResource(R.string.chat_folder_unread_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.unreadOnly,
                                onUnreadOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_mark_unread) },
                                explanation = stringResource(R.string.explanation_organize_folder_unread_only),
                            )
                        }
                        row("mentions") { context ->
                            val title = stringResource(R.string.chat_folder_unread_mentions_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.unreadMentionsOnly,
                                onUnreadMentionsOnlyChange,
                                explanation = stringResource(R.string.explanation_organize_folder_mentions_only),
                                leading = { SettingsLeadingIcon(R.drawable.ic_alternate_email) },
                            )
                        }
                        row("pinned") { context ->
                            val title = stringResource(R.string.chat_folder_pinned_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.pinnedOnly,
                                onPinnedOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_push_pin) },
                                explanation = stringResource(R.string.explanation_organize_folder_pinned_only),
                            )
                        }
                    }
                }
                item {
                    SettingsGroup {
                        row("groups") { context ->
                            val title = stringResource(R.string.chat_folder_groups_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.groupsOnly,
                                onGroupsOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                                explanation = stringResource(R.string.explanation_organize_folder_groups_only),
                            )
                        }
                        row("direct") { context ->
                            val title = stringResource(R.string.chat_folder_direct_chats_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.directChatsOnly,
                                onDirectChatsOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_chat) },
                                explanation = stringResource(R.string.explanation_organize_folder_direct_only),
                            )
                        }
                        row("archived") { context ->
                            val title = stringResource(R.string.chat_folder_archived_only)
                            SettingsSwitch(
                                context,
                                title,
                                state.archivedOnly,
                                onArchivedOnlyChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_archive) },
                                explanation = stringResource(R.string.explanation_organize_folder_archived_only),
                            )
                        }
                        row("muted") { context ->
                            val title = stringResource(R.string.chat_folder_include_muted)
                            SettingsSwitch(
                                context,
                                title,
                                state.includeMuted,
                                onIncludeMutedChange,
                                leading = { SettingsLeadingIcon(R.drawable.ic_notifications_off) },
                                explanation = stringResource(R.string.explanation_organize_folder_include_muted),
                            )
                        }
                    }
                    SettingsExplainer(stringResource(R.string.folder_rule_hint))
                }
            }
            item {
                if (rulesContent == null) SettingsSection(stringResource(R.string.folder_preview))
                SettingsGroup {
                    row("preview") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.folder_preview),
                            modifier = Modifier.testTag("folder.preview"),
                            explanation = stringResource(R.string.explanation_organize_folder_preview),
                            onClick = onOpenPreview,
                            value = if (rulesContent != null) state.previewCount.toString() else null,
                            subtitle =
                                if (rulesContent != null || state.advancedRules) {
                                    null
                                } else {
                                    pluralStringResource(
                                        R.plurals.chat_folder_chat_count,
                                        state.previewCount,
                                        state.previewCount,
                                    )
                                },
                            leading = { SettingsLeadingIcon(R.drawable.ic_visibility) },
                        )
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(WhiteNoiseSpacing.CompactScreenMargin)) {
                    folderDescription(state.description)
                }
            }
            item {
                SettingsGroup {
                    row("showWhenEmpty") { context ->
                        SettingsSwitch(
                            context = context,
                            title = stringResource(R.string.folder_show_when_empty),
                            checked = state.showWhenEmpty,
                            onCheckedChange = onShowWhenEmptyChange,
                            modifier = Modifier.testTag("folder.showWhenEmpty"),
                            explanation = stringResource(R.string.explanation_organize_folder_show_when_empty),
                            leading = { SettingsLeadingIcon(R.drawable.ic_folder_open) },
                        )
                    }
                }
            }
            item {
                SettingsSection(stringResource(R.string.folder_sort_title))
                SettingsGroup {
                    ChatFolderSort.entries.forEach { sort ->
                        row(sort.name) { context ->
                            SettingsChoice(
                                context = context,
                                title = stringResource(folderSortLabel(sort)),
                                selected = state.sort == sort,
                                onClick = { onSortChange(sort) },
                                modifier = Modifier.testTag("folder.sort.${sort.name}"),
                                explanation = stringResource(folderSortExplanation(sort)),
                            )
                        }
                    }
                }
                SettingsExplainer(stringResource(R.string.folder_sort_hint))
            }
            if (!state.isNew) {
                item {
                    Spacer(Modifier.height(WhiteNoiseSpacing.Section))
                    SettingsGroup {
                        row("delete") { context ->
                            SettingsAction(
                                context = context,
                                title = stringResource(R.string.folder_delete_action),
                                onClick = onDelete,
                                modifier = Modifier.testTag("folder.delete"),
                                explanation = stringResource(R.string.explanation_organize_folder_delete),
                                enabled = state.canDelete,
                                destructive = true,
                                leading = {
                                    SettingsLeadingIcon(R.drawable.ic_delete, tint = MaterialTheme.colorScheme.error)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}
