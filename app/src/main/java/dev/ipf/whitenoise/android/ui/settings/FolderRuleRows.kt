@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Flat and grouped rules share one editor. Only siblings compete for the same match mode. */
@Composable
internal fun FolderMatchRow(
    group: SmartFolderFilter.Group,
    tag: String,
    expanded: Boolean,
    onToggleOptions: () -> Unit,
    onMatchChange: (Boolean) -> Unit,
) {
    val label = stringResource(R.string.smart_folder_group_rules)
    val status =
        stringResource(if (expanded) R.string.smart_folder_quick_expanded else R.string.smart_folder_quick_collapsed)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (group.children.size <= 1) {
            TextButton(
                onClick = onToggleOptions,
                modifier =
                    Modifier
                        .weight(1f)
                        .testTag("folder.options.$tag")
                        .explainOnLongPress(
                            Explanation(label, stringResource(R.string.explanation_organize_group_options)),
                        ).semantics { stateDescription = status },
            ) { FolderButtonLabel(label, R.drawable.ic_expand_more, expanded) }
            return@Row
        }
        val all = stringResource(R.string.smart_folder_all)
        val any = stringResource(R.string.smart_folder_any)
        val mode = if (group.all) all else any
        Row(Modifier.weight(1f)) {
            FolderChoice(
                mode,
                listOf(true to all, false to any),
                "folder.match.$tag",
                Explanation(mode, stringResource(R.string.explanation_organize_group_match)),
                onMatchChange,
            )
        }
        IconButton(
            onClick = onToggleOptions,
            modifier =
                Modifier
                    .testTag("folder.options.$tag")
                    .explainOnLongPress(Explanation(label, stringResource(R.string.explanation_organize_group_options)))
                    .semantics { stateDescription = status },
        ) {
            Icon(painterResource(R.drawable.ic_tune), contentDescription = label)
        }
    }
}

/** Keeps presets beside the root add action and respects the nesting limit. */
@Composable
internal fun FolderAddRow(
    tag: String,
    onAdd: (() -> Unit)?,
    presets: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onAdd != null) {
            FolderAddFilterButton(
                onClick = onAdd,
                modifier = Modifier.weight(1f).testTag("folder.add.$tag"),
            )
        }
        presets()
    }
}

/** Keep nested groups in their original positions and paths, even when two siblings look identical. */
@Composable
internal fun FolderRuleRows(
    group: SmartFolderFilter.Group,
    path: List<Int>,
    people: List<WhiteNoisePickerItem>,
    onEdit: (List<Int>, Boolean) -> Unit,
    nested: @Composable (SmartFolderFilter.Group, List<Int>, () -> Unit) -> Unit,
) {
    // Only groups own disclosure state. Rotate a deleted group's key to the unused end of the bounded pool.
    var keys by rememberSaveable { mutableStateOf(IntArray(SmartFolderCodec.MAX_NODES) { it }) }
    val groupIndices = group.children.indices.filter { group.children[it] is SmartFolderFilter.Group }
    var start = 0
    groupIndices.forEachIndexed { ordinal, index ->
        val id = keys[ordinal]
        key(id) {
            ConditionRows(group, start until index, path, people, onEdit)
            val child = group.children[index] as SmartFolderFilter.Group
            nested(child, path + index) {
                keys = keys.filterNot { it == id }.toIntArray() + id
            }
        }
        start = index + 1
    }
    ConditionRows(group, start until group.children.size, path, people, onEdit)
}

/** Renders consecutive conditions using their original positions as edit addresses. */
@Composable
private fun ConditionRows(
    group: SmartFolderFilter.Group,
    indices: IntRange,
    path: List<Int>,
    people: List<WhiteNoisePickerItem>,
    onEdit: (List<Int>, Boolean) -> Unit,
) {
    if (indices.isEmpty()) return
    SettingsGroup {
        indices.forEach { index ->
            val condition = group.children[index] as SmartFolderFilter.Condition
            val address = path + index
            val tag = "folder.condition." + address.joinToString(".")
            row(tag) { context ->
                SettingsLink(
                    context = context,
                    title = conditionSummary(condition, people),
                    onClick = { onEdit(address, false) },
                    modifier = Modifier.testTag(tag),
                    explanation = stringResource(R.string.explanation_organize_condition_row),
                    leading = { SettingsLeadingIcon(conditionIcon(condition.field)) },
                )
            }
        }
    }
}

/** Keeps the mode, size and negation visible when a nested group is closed. */
@Composable
internal fun FolderSubgroup(
    group: SmartFolderFilter.Group,
    tag: String,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val count = group.children.size
    val items = pluralStringResource(R.plurals.smart_folder_group_items, count, count)
    val mode = stringResource(if (group.all) R.string.smart_folder_all else R.string.smart_folder_any)
    val summary = stringResource(R.string.smart_folder_group_summary, mode, items)
    val title = if (group.not) stringResource(R.string.smart_folder_not_summary, summary) else summary
    val status =
        stringResource(if (expanded) R.string.smart_folder_quick_expanded else R.string.smart_folder_quick_collapsed)
    SettingsGroup {
        row("subgroup") { context ->
            SettingsLink(
                context = context,
                title = title,
                onClick = onClick,
                modifier = Modifier.testTag("folder.subgroup." + tag).semantics { stateDescription = status },
                explanation = stringResource(R.string.explanation_organize_group_toggle),
                leading = { SettingsLeadingIcon(R.drawable.ic_filter_list) },
                trailing = { DisclosureChevron(expanded) },
            )
        }
    }
}

/** Edits group negation and offers nesting while there is room for a valid child. */
@Composable
internal fun FolderGroupOptions(
    group: SmartFolderFilter.Group,
    path: List<Int>,
    root: SmartFolderFilter.Group,
    onChange: (SmartFolderFilter.Group) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
        val notLabel =
            if (group.not) {
                stringResource(R.string.smart_folder_not_hint)
            } else {
                stringResource(R.string.smart_folder_include_match)
            }
        FolderChoice(
            notLabel,
            listOf(
                false to stringResource(R.string.smart_folder_include_match),
                true to stringResource(R.string.smart_folder_not_hint),
            ),
            "folder.not." + path.joinToString("."),
            Explanation(notLabel, stringResource(R.string.explanation_organize_group_not)),
        ) { onChange(root.updateAt(path, group.copy(not = it))) }
        if (path.size < SmartFolderCodec.MAX_DEPTH - 1 && root.nodeCount() < SmartFolderCodec.MAX_NODES - 1) {
            TextButton(
                onClick = {
                    onChange(
                        root.updateAt(
                            path,
                            group.copy(children = group.children + SmartFolderFilter.Group()),
                        ),
                    )
                },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .explainOnLongPress(
                            Explanation(
                                stringResource(R.string.smart_folder_group),
                                stringResource(R.string.explanation_organize_add_group),
                            ),
                        ),
            ) { Text(stringResource(R.string.smart_folder_group)) }
        }
    }
}

/** Explains the rule limit and lets the user remove a nested group. */
@Composable
internal fun FolderGroupFooter(
    path: List<Int>,
    root: SmartFolderFilter.Group,
    onRemove: () -> Unit,
) {
    if (path.isEmpty() && root.nodeCount() < SmartFolderCodec.MAX_NODES - 1) return
    Column(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)) {
        if (root.nodeCount() >= SmartFolderCodec.MAX_NODES - 1 || path.size >= SmartFolderCodec.MAX_DEPTH - 1) {
            Text(stringResource(R.string.smart_folder_limit), style = MaterialTheme.typography.bodySmall)
        }
        if (path.isNotEmpty()) {
            TextButton(
                onClick = onRemove,
                modifier =
                    Modifier.explainOnLongPress(
                        Explanation(
                            stringResource(R.string.smart_folder_remove_group),
                            stringResource(R.string.explanation_organize_remove_group),
                        ),
                    ),
            ) { Text(stringResource(R.string.smart_folder_remove_group)) }
        }
    }
}

/** Identifies the condition's field while its text conveys the selected value. */
private fun conditionIcon(field: FolderField): Int =
    when (field) {
        FolderField.PARTICIPANTS -> R.drawable.ic_person
        FolderField.UNREAD -> R.drawable.ic_mark_unread
        FolderField.MENTIONS -> R.drawable.ic_alternate_email
        FolderField.DRAFT -> R.drawable.ic_edit_note
        FolderField.PENDING_SEND -> R.drawable.ic_schedule
        FolderField.MUTED -> R.drawable.ic_notifications_off
        FolderField.ARCHIVED -> R.drawable.ic_archive
        FolderField.ACCEPTED -> R.drawable.ic_check
        FolderField.TYPE -> R.drawable.ic_forum
        FolderField.TITLE -> R.drawable.ic_chat
        FolderField.PINNED -> R.drawable.ic_push_pin
    }
