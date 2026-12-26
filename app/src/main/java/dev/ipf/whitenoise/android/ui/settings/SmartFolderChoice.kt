@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.DisclosureChevron
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress

/** One recognizable add action shared by simple, advanced and nested rules. */
@Composable
internal fun FolderAddFilterButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = stringResource(R.string.smart_folder_add)
    OutlinedButton(
        onClick = onClick,
        modifier =
            modifier
                .heightIn(min = 48.dp)
                .explainOnLongPress(label, R.string.explanation_organize_add_filter),
    ) {
        Icon(painterResource(R.drawable.ic_add), contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}

/**
 * A small inline choice that stays with the rule it qualifies (docs/ui-patterns.md, single-choice pickers): the
 * button shows the current value and opens the shared menu, where each option is a radio choice and the current one
 * is checked. Choosing applies at once and closes.
 */
@Composable
internal fun <T> FolderChoice(
    label: String,
    options: List<Pair<T, String>>,
    tag: String,
    explanation: Explanation? = null,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Column {
        TextButton(
            onClick = { open = true },
            modifier = Modifier.fillMaxWidth().testTag(tag).explainOnLongPress(explanation),
        ) {
            FolderButtonLabel(label, R.drawable.ic_expand_more, open)
        }
        WhiteNoiseDropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            items =
                options.map { (value, title) ->
                    WhiteNoiseMenuItem(label = title, selected = title == label, onClick = { onSelect(value) })
                },
        )
    }
}

/** A folder button label with a trailing glyph: a [DisclosureChevron] when [expanded] is set, else [icon]. */
@Composable
internal fun FolderButtonLabel(
    label: String,
    icon: Int,
    expanded: Boolean? = null,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        EmojiLabel(label, Modifier.weight(1f))
        if (expanded != null) {
            DisclosureChevron(expanded)
        } else {
            Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

/** Both condition editors expose the same disclosure and match polarity. */
@Composable
internal fun FolderConditionOptions(
    expanded: Boolean,
    onToggle: () -> Unit,
    negated: Boolean,
    onNegatedChange: (Boolean) -> Unit,
) {
    val more = stringResource(R.string.more_options)
    val status =
        stringResource(if (expanded) R.string.smart_folder_quick_expanded else R.string.smart_folder_quick_collapsed)
    TextButton(
        onClick = onToggle,
        modifier =
            Modifier
                .testTag("folder.conditionOptions")
                .explainOnLongPress(Explanation(more, stringResource(R.string.explanation_organize_cond_options)))
                .semantics { stateDescription = status },
    ) {
        FolderButtonLabel(more, R.drawable.ic_expand_more, expanded)
    }
    if (!expanded) return
    val include = stringResource(R.string.smart_folder_include_match)
    val exclude = stringResource(R.string.smart_folder_negate_condition)
    val label = if (negated) exclude else include
    FolderChoice(
        label,
        listOf(false to include, true to exclude),
        "folder.conditionNot",
        Explanation(label, stringResource(R.string.explanation_organize_cond_not)),
        onNegatedChange,
    )
}
