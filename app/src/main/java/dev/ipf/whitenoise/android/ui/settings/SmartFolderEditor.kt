@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

internal fun defaultSmartFolder() =
    SmartFolderFilter.Group(
        children =
            listOf(
                SmartFolderFilter.Condition(FolderField.ARCHIVED, FolderMode.NONE),
                SmartFolderFilter.Condition(FolderField.ACCEPTED),
            ),
    )

/** Immutable path edits keep the tree and unsaved form separate from the folder store. */
@Suppress("ReturnCount") // Missing paths are stale edit callbacks; reject them without touching siblings.
internal fun SmartFolderFilter.Group.updateAt(
    path: List<Int>,
    replacement: SmartFolderFilter?,
): SmartFolderFilter.Group {
    if (path.isEmpty()) return replacement as? SmartFolderFilter.Group ?: this
    val index = path.first()
    if (index !in children.indices) return this
    val updated =
        if (path.size == 1) {
            replacement
        } else {
            (children[index] as? SmartFolderFilter.Group)?.updateAt(
                path.drop(1),
                replacement,
            ) ?: return this
        }
    return copy(
        children =
            children.flatMapIndexed {
                i,
                child,
                ->
                if (i != index) listOf(child) else listOfNotNull(updated)
            },
    )
}

internal fun SmartFolderFilter.Group.nodeAt(path: List<Int>): SmartFolderFilter? =
    if (path.isEmpty()) {
        this
    } else {
        children.getOrNull(path.first())?.let {
            if (path.size == 1) it else (it as? SmartFolderFilter.Group)?.nodeAt(path.drop(1))
        }
    }

internal fun SmartFolderFilter.nodeCount(): Int =
    when (this) {
        is SmartFolderFilter.Condition -> 1
        is SmartFolderFilter.Group -> 1 + children.sumOf { it.nodeCount() }
    }

/** Edits active conditions in place and shows [presets] once beside the root add action. */
@Composable
internal fun SmartFolderEditor(
    root: SmartFolderFilter.Group,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onChange: (SmartFolderFilter.Group) -> Unit,
    presets: @Composable () -> Unit = {},
) {
    // Add and edit paths belong to separate dialogs; dismissing either leaves the draft untouched.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var adding by rememberSaveable { mutableStateOf<String?>(null) }
    SmartFolderGroup(
        root,
        emptyList(),
        root,
        people,
        onChange,
        presets = presets,
        onEdit = { path, add ->
            if (add) adding = path.joinToString(",") else editing = path.joinToString(",")
        },
    )
    adding?.let { token ->
        val path = token.split(',').filter(String::isNotEmpty).map(String::toInt)
        SmartFolderAddFilter(
            people,
            resolveKey,
            onDismiss = { adding = null },
            onDone = { condition ->
                val group = root.nodeAt(path) as? SmartFolderFilter.Group
                if (group != null) onChange(root.updateAt(path, group.copy(children = group.children + condition)))
                adding = null
            },
        )
    }
    editing?.let { token ->
        val path = token.split(',').filter(String::isNotEmpty).map(String::toInt)
        val initial = root.nodeAt(path) as? SmartFolderFilter.Condition
        if (initial != null) {
            key(token) {
                SmartFolderConditionDialog(
                    initial,
                    people,
                    resolveKey,
                    onDismiss = { editing = null },
                    onRemove = {
                        onChange(root.updateAt(path, null))
                        editing = null
                    },
                    onDone = { condition ->
                        onChange(root.updateAt(path, condition))
                        editing = null
                    },
                )
            }
        }
    }
}

/** Opening a group never rewrites its child order, match mode or negation. */
@Composable
@Suppress("LongParameterList") // Each level shares the draft and callbacks but owns its path and disclosure.
private fun SmartFolderGroup(
    group: SmartFolderFilter.Group,
    path: List<Int>,
    root: SmartFolderFilter.Group,
    people: List<WhiteNoisePickerItem>,
    onChange: (SmartFolderFilter.Group) -> Unit,
    onEdit: (List<Int>, Boolean) -> Unit,
    onRemove: () -> Unit = {},
    presets: @Composable () -> Unit = {},
) {
    var expanded by rememberSaveable { mutableStateOf(path.isEmpty()) }
    var optionsExpanded by rememberSaveable { mutableStateOf(group.not) }
    val tag = path.joinToString(".")
    val canAdd = path.size < SmartFolderCodec.MAX_DEPTH && root.nodeCount() < SmartFolderCodec.MAX_NODES
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = if (path.isEmpty()) 0.dp else 12.dp)
            .testTag("folder.group.$tag"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (path.isNotEmpty()) FolderSubgroup(group, tag, expanded) { expanded = !expanded }
        if (expanded) {
            if (group.children.isNotEmpty() || group.not || optionsExpanded) {
                FolderMatchRow(group, tag, optionsExpanded, { optionsExpanded = !optionsExpanded }) {
                    onChange(root.updateAt(path, group.copy(all = it)))
                }
            }
            if (optionsExpanded) {
                FolderGroupOptions(group, path, root, onChange)
            } else if (group.not) {
                SettingsExplainer(stringResource(R.string.smart_folder_not_hint))
            }
            if (group.children.isEmpty() && path.isNotEmpty()) {
                SettingsExplainer(stringResource(R.string.smart_folder_empty_group))
            }
            FolderRuleRows(group, path, people, onEdit) { child, address, releaseKey ->
                SmartFolderGroup(
                    child,
                    address,
                    root,
                    people,
                    onChange,
                    onEdit,
                    onRemove = {
                        releaseKey()
                        onChange(root.updateAt(address, null))
                    },
                )
            }
            FolderAddRow(tag, onAdd = if (canAdd) ({ onEdit(path, true) }) else null, presets = presets)
            FolderGroupFooter(path, root, onRemove)
        }
    }
}

private const val KEY_PREVIEW_LENGTH = 12

/** A rule's one-line summary, such as "Title: Garden", prefixed with NOT when the rule is negated. */
@Composable
internal fun conditionSummary(
    condition: SmartFolderFilter.Condition,
    people: List<WhiteNoisePickerItem>,
): String {
    val field = stringResource(fieldLabel(condition.field))
    val detail =
        when (condition.field) {
            FolderField.PARTICIPANTS -> {
                val names =
                    condition.values.joinToString { hex ->
                        people.firstOrNull { it.id == hex }?.title ?: hex.take(KEY_PREVIEW_LENGTH) + "…"
                    }
                // One chosen person reads as the person alone, more as the mode and the people.
                if (condition.mode == FolderMode.ANY_OF && condition.values.size == 1) {
                    names
                } else {
                    val mode = stringResource(modeLabel(condition.mode))
                    stringResource(R.string.smart_folder_condition_summary, mode, names)
                }
            }
            FolderField.TITLE -> condition.values.firstOrNull().orEmpty()
            else -> stringResource(conditionModeLabel(condition.field, condition.mode))
        }
    val summary =
        when (condition.field) {
            FolderField.PARTICIPANTS, FolderField.TITLE ->
                stringResource(R.string.smart_folder_condition_summary, field, detail)
            FolderField.ACCEPTED -> field
            FolderField.MUTED, FolderField.ARCHIVED, FolderField.PINNED ->
                stringResource(quickFilterLabel(condition.field, condition.mode))
            else -> detail
        }
    val excludesAccepted = condition.field == FolderField.ACCEPTED && condition.mode == FolderMode.NONE
    val negated = condition.not != excludesAccepted
    return if (negated) stringResource(R.string.smart_folder_not_summary, summary) else summary
}

/**
 * Edits one filter condition without touching the draft until Save. Short conditions stay in this dialog. A People
 * condition opens [SmartFolderPeopleConditionPage] instead, so choosing people never chains dialog → picker sheet.
 */
@Composable
@Suppress(
    "LongMethod",
    "CyclomaticComplexMethod",
) // Transient form state and property controls share one dialog lifetime.
internal fun SmartFolderConditionDialog(
    initial: SmartFolderFilter.Condition,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onDismiss: () -> Unit,
    onRemove: (() -> Unit)?,
    onDone: (SmartFolderFilter.Condition) -> Unit,
) {
    if (initial.field == FolderField.PARTICIPANTS) {
        SmartFolderPeopleConditionPage(initial, people, resolveKey, onDismiss, onRemove, onDone)
        return
    }
    val field = initial.field
    var mode by rememberSaveable { mutableStateOf(initial.mode) }
    var not by rememberSaveable { mutableStateOf(initial.not) }
    var optionsExpanded by rememberSaveable { mutableStateOf(initial.not) }
    val keyword =
        rememberTextFieldState(
            if (initial.field == FolderField.TITLE) initial.values.firstOrNull().orEmpty() else "",
        )
    val modes =
        when (field) {
            FolderField.TYPE -> listOf(FolderMode.DIRECT, FolderMode.GROUP)
            FolderField.TITLE -> listOf(FolderMode.CONTAINS)
            else -> listOf(FolderMode.PRESENT, FolderMode.NONE)
        }
    val condition =
        SmartFolderFilter.Condition(
            field,
            mode,
            when (field) {
                FolderField.TITLE -> setOf(keyword.text.toString().trim())
                else -> emptySet()
            },
            not,
        )
    val valid = SmartFolderCodec.valid(SmartFolderFilter.Group(children = listOf(condition)))
    run {
        WhiteNoiseAlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(stringResource(fieldLabel(field))) },
            text = {
                Column(
                    Modifier.fadingVerticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (field != FolderField.TITLE) {
                        FolderChoice(
                            stringResource(conditionModeLabel(field, mode)),
                            modes.map {
                                it to stringResource(conditionModeLabel(field, it))
                            },
                            "folder.mode",
                            Explanation(
                                stringResource(conditionModeLabel(field, mode)),
                                stringResource(R.string.explanation_organize_cond_mode),
                            ),
                        ) {
                            mode =
                                it
                        }
                    }
                    if (field == FolderField.TITLE) {
                        WhiteNoiseTextField(
                            state = keyword,
                            label = {
                                Text(stringResource(R.string.smart_folder_keyword))
                            },
                            supportingText = {
                                Text(stringResource(R.string.smart_folder_keyword_hint))
                            },
                            lineLimits = TextFieldLineLimits.SingleLine,
                        )
                    }
                    if (field == FolderField.UNREAD) {
                        Text(
                            stringResource(R.string.smart_folder_unread_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (mode == FolderMode.NONE) {
                            val hint = stringResource(R.string.smart_folder_read_help)
                            Text(hint, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (field == FolderField.PENDING_SEND) {
                        Text(
                            stringResource(R.string.smart_folder_pending_hint),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(
                        onClick = { optionsExpanded = !optionsExpanded },
                        modifier =
                            Modifier
                                .testTag("folder.conditionOptions")
                                .explainOnLongPress(
                                    Explanation(
                                        stringResource(R.string.more_options),
                                        stringResource(R.string.explanation_organize_cond_options),
                                    ),
                                ),
                    ) {
                        FolderButtonLabel(
                            stringResource(R.string.more_options),
                            R.drawable.ic_expand_more,
                            optionsExpanded,
                        )
                    }
                    if (optionsExpanded) {
                        val negateLabel =
                            if (not) {
                                stringResource(R.string.smart_folder_negate_condition)
                            } else {
                                stringResource(R.string.smart_folder_include_match)
                            }
                        FolderChoice(
                            negateLabel,
                            listOf(
                                false to stringResource(R.string.smart_folder_include_match),
                                true to stringResource(R.string.smart_folder_negate_condition),
                            ),
                            "folder.conditionNot",
                            Explanation(negateLabel, stringResource(R.string.explanation_organize_cond_not)),
                        ) {
                            not =
                                it
                        }
                    }
                    onRemove?.let { remove ->
                        TextButton(
                            onClick = remove,
                            modifier =
                                Modifier.explainOnLongPress(
                                    Explanation(
                                        stringResource(R.string.smart_folder_ignore),
                                        stringResource(R.string.explanation_organize_cond_remove),
                                    ),
                                ),
                        ) { Text(stringResource(R.string.smart_folder_ignore)) }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = valid,
                    onClick = {
                        onDone(condition)
                    },
                    modifier = Modifier.testTag("folder.conditionDone"),
                ) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

internal fun fieldLabel(field: FolderField): Int =
    when (field) {
        FolderField.UNREAD -> R.string.smart_folder_unread
        FolderField.MENTIONS -> R.string.smart_folder_mentions
        FolderField.PARTICIPANTS -> R.string.smart_folder_participants
        FolderField.DRAFT -> R.string.smart_folder_draft
        FolderField.PENDING_SEND -> R.string.smart_folder_pending
        FolderField.MUTED -> R.string.smart_folder_muted
        FolderField.ARCHIVED -> R.string.smart_folder_archived
        FolderField.ACCEPTED -> R.string.smart_folder_accepted
        FolderField.TYPE -> R.string.smart_folder_type
        FolderField.TITLE -> R.string.smart_folder_title
        FolderField.PINNED -> R.string.smart_folder_pinned
    }

private fun modeLabel(mode: FolderMode): Int =
    when (mode) {
        FolderMode.PRESENT -> R.string.smart_folder_present
        FolderMode.NONE -> R.string.smart_folder_none
        FolderMode.ANY_OF -> R.string.smart_folder_any_people
        FolderMode.ALL_OF -> R.string.smart_folder_all_people
        FolderMode.EXCLUDES -> R.string.smart_folder_excludes
        FolderMode.DIRECT -> R.string.smart_folder_direct
        FolderMode.GROUP -> R.string.smart_folder_chat_group
        FolderMode.CONTAINS -> R.string.smart_folder_keyword_hint
    }

internal fun conditionModeLabel(
    field: FolderField,
    mode: FolderMode,
): Int =
    when (field) {
        FolderField.UNREAD ->
            if (mode == FolderMode.NONE) {
                R.string.smart_folder_no_unread
            } else {
                R.string.smart_folder_has_unread
            }
        FolderField.MENTIONS ->
            if (mode == FolderMode.NONE) {
                R.string.smart_folder_no_mentions
            } else {
                R.string.smart_folder_has_mentions
            }
        FolderField.DRAFT ->
            if (mode == FolderMode.NONE) {
                R.string.smart_folder_no_draft
            } else {
                R.string.smart_folder_has_draft
            }
        FolderField.PENDING_SEND ->
            if (mode == FolderMode.NONE) {
                R.string.smart_folder_no_pending
            } else {
                R.string.smart_folder_has_pending
            }
        FolderField.MUTED, FolderField.ARCHIVED, FolderField.ACCEPTED, FolderField.PINNED ->
            if (mode == FolderMode.NONE) R.string.no else R.string.yes
        else -> modeLabel(mode)
    }
