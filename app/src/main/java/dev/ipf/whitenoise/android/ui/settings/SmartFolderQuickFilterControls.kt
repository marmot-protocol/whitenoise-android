@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicHeight
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress

/**
 * Three-state controls edit the same draft tree as Advanced. A neutral row adds no condition for its field; a rule
 * left with no conditions at all matches nothing automatically, which the empty-rule notice says.
 */
@Composable
internal fun SmartFolderQuickFilterControls(
    root: SmartFolderFilter.Group,
    onChange: (SmartFolderFilter.Group) -> Unit,
    starting: Boolean = false,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val hint = if (starting) R.string.folder_first_filter_hint else R.string.smart_folder_quick_hint
        Text(stringResource(hint), style = MaterialTheme.typography.bodySmall)
        root.quickMode(FolderField.ACCEPTED)?.let { mode ->
            Text(
                stringResource(
                    if (mode == FolderMode.PRESENT) {
                        R.string.smart_folder_quick_accepted
                    } else {
                        R.string.smart_folder_quick_not_accepted
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!starting && root.children.isEmpty()) {
            Text(stringResource(R.string.smart_folder_empty), style = MaterialTheme.typography.bodySmall)
        }
        quickFolderFields.forEach { field ->
            QuickFilterRow(root, field) { mode ->
                val updated =
                    if (starting) {
                        firstFolderRule(SmartFolderFilter.Condition(field, mode))
                    } else {
                        root.toggleQuickFilter(field, mode)
                    }
                onChange(updated)
            }
        }
        if (starting) return@Column
        TextButton(
            onClick = { onChange(root.resetQuickFilters()) },
            enabled = quickFolderFields.any { root.quickMode(it) != null },
            modifier =
                Modifier
                    .testTag("folder.quick.reset")
                    .explainOnLongPress(
                        Explanation(
                            stringResource(R.string.smart_folder_quick_reset),
                            stringResource(R.string.explanation_organize_quick_reset),
                        ),
                    ),
        ) { Text(stringResource(R.string.smart_folder_quick_reset)) }
    }
}

@Composable
private fun QuickFilterRow(
    root: SmartFolderFilter.Group,
    field: FolderField,
    onSelect: (FolderMode) -> Unit,
) {
    val positive = if (field == FolderField.TYPE) FolderMode.DIRECT else FolderMode.PRESENT
    val negative = if (field == FolderField.TYPE) FolderMode.GROUP else FolderMode.NONE
    val selection = root.quickMode(field)
    val stateLabel =
        selection?.let { stringResource(quickFilterLabel(field, it)) }
            ?: stringResource(R.string.smart_folder_quick_neutral)
    val rowState =
        stringResource(
            R.string.smart_folder_quick_state,
            stringResource(fieldLabel(field)),
            stateLabel,
        )
    Row(
        Modifier.fillMaxWidth().boundedIntrinsicHeight(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(positive, negative).forEach { mode ->
            val active = selection == mode
            WhiteNoiseFilterChip(
                selected = active,
                onClick = { onSelect(mode) },
                label = {
                    Text(
                        stringResource(quickFilterLabel(field, mode)),
                        Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                    )
                },
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .testTag("folder.quick.${field.name}.${mode.name}")
                        .explainOnLongPress(
                            Explanation(
                                stringResource(quickFilterLabel(field, mode)),
                                stringResource(quickFilterExplanation(field)),
                            ),
                        ).semantics { stateDescription = rowState },
            )
        }
    }
}

private fun quickFilterExplanation(field: FolderField): Int =
    when (field) {
        FolderField.UNREAD -> R.string.explanation_organize_quick_unread
        FolderField.MENTIONS -> R.string.explanation_organize_quick_mentions
        FolderField.DRAFT -> R.string.explanation_organize_quick_draft
        FolderField.MUTED -> R.string.explanation_organize_quick_muted
        FolderField.PINNED -> R.string.explanation_organize_quick_pinned
        FolderField.ARCHIVED -> R.string.explanation_organize_quick_archived
        else -> R.string.explanation_organize_quick_type
    }

/** The button label for [mode] in [field]'s paired row. */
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
