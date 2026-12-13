@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderCodec
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.references
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoisePickerItem
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Shared by the live editing session and render tests; replacement is always an explicit draft edit. */
@Composable
@Suppress("LongMethod") // One bounded section with a shared replacement confirmation.
internal fun SmartFolderRulePanel(
    state: SmartFolderPanelState,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onChange: (SmartFolderFilter.Group) -> Unit,
    legacyControls: @Composable () -> Unit,
) {
    val editSimpleRules = rememberSaveable { state.confirmSimpleReplacement }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingPayload by rememberSaveable { mutableStateOf<String?>(null) }
    val requestRules: (SmartFolderFilter.Group) -> Unit = { tree ->
        if (state.advanced || state.confirmSimpleReplacement) {
            pendingPayload = SmartFolderCodec.encode(tree)
        } else {
            onChange(tree)
        }
    }
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SectionHeader(
            text = stringResource(R.string.folder_rules),
            contentPadding = PaddingValues(0.dp),
        ) {
            SmartFolderPresetMenu { requestRules(firstFolderRule(it)) }
        }
        if (state.advanced) {
            SmartFolderAutomaticRules(state.root, people, resolveKey, onChange, requestRules)
        } else {
            if (editSimpleRules) {
                legacyControls()
                ReplaceWithQuickFilters { requestRules(defaultSmartFolder()) }
            } else {
                SmartFolderQuickFilterControls(
                    root = SmartFolderFilter.Group(),
                    starting = true,
                    onChange = requestRules,
                )
            }
            FolderAddFilterButton(
                onClick = { adding = true },
                modifier = Modifier.fillMaxWidth().testTag("folder.add."),
            )
        }
    }
    if (adding) {
        SmartFolderAddFilter(
            people,
            resolveKey,
            onDismiss = { adding = false },
            onDone = { condition ->
                adding = false
                requestRules(firstFolderRule(condition))
            },
        )
    }
    pendingPayload?.let { payload ->
        ConfirmDialog(
            title = stringResource(R.string.smart_folder_replace),
            message = stringResource(R.string.smart_folder_replace_hint),
            confirmLabel = stringResource(R.string.smart_folder_replace),
            destructive = true,
            onConfirm = {
                SmartFolderCodec.decode(payload)?.let(onChange)
                pendingPayload = null
            },
            onDismiss = { pendingPayload = null },
            confirmTag = "folder.confirmPreset",
            confirmModifier =
                Modifier.explainOnLongPress(
                    Explanation(
                        stringResource(R.string.smart_folder_replace),
                        stringResource(R.string.explanation_organize_replace_rules),
                    ),
                ),
        )
    }
}

/** A first choice replaces any default for the same field, including archive scope. */
internal fun firstFolderRule(choice: SmartFolderFilter.Condition): SmartFolderFilter.Group {
    val defaults = defaultSmartFolder()
    val remaining = defaults.children.filterNot { (it as? SmartFolderFilter.Condition)?.field == choice.field }
    return defaults.copy(children = remaining + choice)
}

@Composable
private fun ReplaceWithQuickFilters(onClick: () -> Unit) {
    val label = stringResource(R.string.smart_folder_quick_start)
    TextButton(
        onClick = onClick,
        modifier =
            Modifier
                .testTag("folder.quick.start")
                .explainOnLongPress(Explanation(label, stringResource(R.string.explanation_organize_quick_start))),
    ) { Text(label) }
}

/** Automatic rule presentation owns only its saveable disclosure; draft edits still use the screen owner. */
@Composable
private fun SmartFolderAutomaticRules(
    root: SmartFolderFilter.Group?,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onChange: (SmartFolderFilter.Group) -> Unit,
    requestRules: (SmartFolderFilter.Group) -> Unit,
) {
    var advancedExpanded by rememberSaveable { mutableStateOf(false) }
    if (root == null) {
        Text(stringResource(R.string.smart_folder_invalid), color = MaterialTheme.colorScheme.error)
        TextButton(
            onClick = { requestRules(defaultSmartFolder()) },
            modifier =
                Modifier.explainOnLongPress(
                    Explanation(
                        stringResource(R.string.smart_folder_start),
                        stringResource(R.string.explanation_organize_reset_filters),
                    ),
                ),
        ) {
            Text(stringResource(R.string.smart_folder_start))
        }
    } else {
        if (root.references(FolderField.PENDING_SEND)) {
            Text(stringResource(R.string.smart_folder_pending_hint), style = MaterialTheme.typography.bodySmall)
        }
        val quickCompatible = root.supportsQuickFilters()
        if (quickCompatible) {
            if (!advancedExpanded) SmartFolderQuickFilterControls(root, onChange)
            val advancedState =
                stringResource(
                    if (advancedExpanded) {
                        R.string.smart_folder_quick_expanded
                    } else {
                        R.string.smart_folder_quick_collapsed
                    },
                )
            TextButton(
                onClick = { advancedExpanded = !advancedExpanded },
                modifier =
                    Modifier
                        .testTag("folder.quick.advanced")
                        .explainOnLongPress(
                            Explanation(
                                stringResource(R.string.advanced),
                                stringResource(R.string.explanation_organize_quick_advanced),
                            ),
                        ).semantics {
                            stateDescription = advancedState
                        },
            ) {
                FolderButtonLabel(
                    stringResource(R.string.advanced),
                    R.drawable.ic_expand_more,
                    advancedExpanded,
                )
            }
        }
        if (!quickCompatible || advancedExpanded) SmartFolderEditor(root, people, resolveKey, onChange)
    }
}

/** The presets overflow: commands that replace the rules, anchored to their ⋮ button on the shared menu. */
@Composable
private fun SmartFolderPresetMenu(onSelect: (SmartFolderFilter.Condition) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        val presetsLabel = stringResource(R.string.smart_folder_presets)
        IconButton(
            onClick = { open = true },
            modifier =
                Modifier
                    .testTag("folder.presets")
                    .explainOnLongPress(
                        Explanation(
                            presetsLabel,
                            stringResource(R.string.explanation_organize_presets_menu),
                        ),
                    ),
        ) {
            Icon(painterResource(R.drawable.ic_more_vert), presetsLabel)
        }
        WhiteNoiseDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            items =
                folderPresets.map { preset ->
                    val label = stringResource(preset.title)
                    WhiteNoiseMenuItem(
                        label = label,
                        onClick = { onSelect(preset.condition) },
                        modifier = Modifier.explainOnLongPress(Explanation(label, stringResource(preset.help))),
                    )
                },
        )
    }
}

private data class FolderPreset(
    val title: Int,
    val help: Int,
    val condition: SmartFolderFilter.Condition,
)

internal fun presetTitle(root: SmartFolderFilter.Group): Int? =
    folderPresets.firstOrNull { firstFolderRule(it.condition) == root }?.title

private val folderPresets =
    listOf(
        FolderPreset(
            R.string.smart_folder_preset_read,
            R.string.explanation_organize_preset_read,
            SmartFolderFilter.Condition(FolderField.UNREAD, FolderMode.NONE),
        ),
        FolderPreset(
            R.string.smart_folder_preset_mentions,
            R.string.explanation_organize_preset_mentions,
            SmartFolderFilter.Condition(FolderField.MENTIONS),
        ),
        FolderPreset(
            R.string.smart_folder_pending,
            R.string.explanation_organize_filter_pending,
            SmartFolderFilter.Condition(FolderField.PENDING_SEND),
        ),
    )
