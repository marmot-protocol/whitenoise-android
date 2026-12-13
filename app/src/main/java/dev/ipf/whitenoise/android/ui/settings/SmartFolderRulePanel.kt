@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
    onIncludeAll: (() -> Unit)? = null,
    legacyControls: @Composable () -> Unit,
) {
    val openedWithRules = rememberSaveable { state.confirmSimpleReplacement }
    var editSimpleRules by rememberSaveable { mutableStateOf(false) }
    var adding by rememberSaveable { mutableStateOf(false) }
    var pendingPayload by rememberSaveable { mutableStateOf<String?>(null) }
    val requestRules: (SmartFolderFilter.Group) -> Unit = { tree ->
        if (state.advanced || state.confirmSimpleReplacement) {
            pendingPayload = SmartFolderCodec.encode(tree)
        } else {
            onChange(tree)
        }
    }
    val presets: @Composable () -> Unit = {
        val includeAll = onIncludeAll?.takeUnless { state.advanced || state.confirmSimpleReplacement }
        SmartFolderPresetMenu(includeAll, state.root, requestRules)
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (state.advanced) {
            SmartFolderAutomaticRules(state.root, people, resolveKey, onChange, requestRules, presets)
        } else {
            if (openedWithRules || state.confirmSimpleReplacement || editSimpleRules) {
                SavedFilterDisclosure(editSimpleRules) { editSimpleRules = !editSimpleRules }
                if (editSimpleRules) legacyControls()
            }
            FolderAddRow("", onAdd = { adding = true }, presets = presets)
        }
    }
    if (adding) {
        SmartFolderAddFilter(
            people,
            resolveKey,
            firstFilter = true,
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

/** Reveals saved switches without converting the rule to a new format. */
@Composable
private fun SavedFilterDisclosure(
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.smart_folder_edit_legacy)
    val status =
        stringResource(if (expanded) R.string.smart_folder_quick_expanded else R.string.smart_folder_quick_collapsed)
    TextButton(
        onClick = onClick,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .testTag("folder.legacy")
                .explainOnLongPress(Explanation(label, stringResource(R.string.explanation_organize_legacy_edit)))
                .semantics { stateDescription = status },
    ) { FolderButtonLabel(label, R.drawable.ic_expand_more, expanded) }
}

/** Keeps unsupported rules recoverable and flags uncertain pending-message matches. */
@Composable
private fun SmartFolderAutomaticRules(
    root: SmartFolderFilter.Group?,
    people: List<WhiteNoisePickerItem>,
    resolveKey: suspend (String) -> String?,
    onChange: (SmartFolderFilter.Group) -> Unit,
    requestRules: (SmartFolderFilter.Group) -> Unit,
    presets: @Composable () -> Unit,
) {
    if (root == null) {
        Text(
            stringResource(R.string.smart_folder_invalid),
            modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            color = MaterialTheme.colorScheme.error,
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val label = stringResource(R.string.smart_folder_start)
            TextButton(
                onClick = { requestRules(defaultSmartFolder()) },
                modifier =
                    Modifier.weight(1f).explainOnLongPress(
                        Explanation(label, stringResource(R.string.explanation_organize_reset_filters)),
                    ),
            ) { Text(label) }
            presets()
        }
    } else {
        if (root.references(FolderField.PENDING_SEND)) {
            SettingsExplainer(stringResource(R.string.smart_folder_pending_hint))
        }
        SmartFolderEditor(root, people, resolveKey, onChange, presets)
    }
}

/** The presets overflow: commands that replace the rules, anchored to their ⋮ button on the shared menu. */
@Composable
private fun SmartFolderPresetMenu(
    onIncludeAll: (() -> Unit)?,
    root: SmartFolderFilter.Group?,
    requestRules: (SmartFolderFilter.Group) -> Unit,
) {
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
        val active =
            onIncludeAll?.let { includeAll ->
                val label = stringResource(R.string.folder_all_active)
                val help = stringResource(R.string.explanation_organize_folder_include_all)
                WhiteNoiseMenuItem(
                    label = label,
                    onClick = includeAll,
                    modifier = Modifier.explainOnLongPress(Explanation(label, help)),
                )
            }
        val cleared = remember(root) { root?.resetQuickFilters()?.takeUnless { it == root } }
        val reset =
            cleared?.let { rules ->
                val label = stringResource(R.string.smart_folder_start)
                val help = stringResource(R.string.explanation_organize_quick_reset)
                WhiteNoiseMenuItem(
                    label = label,
                    onClick = { requestRules(rules) },
                    modifier = Modifier.explainOnLongPress(Explanation(label, help)),
                )
            }
        WhiteNoiseDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            items =
                listOfNotNull(active, reset) +
                    folderPresets.map { preset ->
                        val label = stringResource(preset.title)
                        WhiteNoiseMenuItem(
                            label = label,
                            onClick = { requestRules(firstFolderRule(preset.condition)) },
                            modifier = Modifier.explainOnLongPress(Explanation(label, stringResource(preset.help))),
                        )
                    },
        )
    }
}

/** Pairs the menu label and help text with the condition added to the default scope. */
private data class FolderPreset(
    val title: Int,
    val help: Int,
    val condition: SmartFolderFilter.Condition,
)

/** Names a preset only while its full rule and default scope still match. */
internal fun presetTitle(root: SmartFolderFilter.Group): Int? {
    val preset = folderPresets.firstOrNull { firstFolderRule(it.condition) == root }
    return preset?.title
}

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
