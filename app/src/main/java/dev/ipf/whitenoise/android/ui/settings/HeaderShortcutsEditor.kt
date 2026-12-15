@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.state.toggled
import dev.ipf.whitenoise.android.ui.common.DialogToggleControl
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogToggleRow
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/**
 * The account and chat editor of the header shortcut list: Default follows the parent list, and checking or
 * unchecking a shortcut starts this level's own list from the one shown. The choice is saved once, when it closes.
 * Without a usable speech engine Read aloud is offered only while the shown list has it, as on the device page, and
 * a hidden Read aloud stays in the list.
 */
internal object HeaderShortcutsEditor : ScopedSettingEditor<List<HeaderShortcut>> {
    @Composable
    override fun label(value: List<HeaderShortcut>): String =
        if (value.isEmpty()) {
            stringResource(R.string.header_shortcuts_none)
        } else {
            pluralStringResource(R.plurals.header_shortcuts_count, value.size, value.size)
        }

    @Composable
    override fun Editor(request: ScopedSettingEditRequest<List<HeaderShortcut>>) {
        HeaderShortcutsDialog(request)
    }
}

@Composable
private fun HeaderShortcutsDialog(request: ScopedSettingEditRequest<List<HeaderShortcut>>) {
    var draft by remember { mutableStateOf(request.explicit) }
    val parent = request.parent
    val shown = draft ?: parent.value
    val defaultLabel = stringResource(R.string.setting_default_value, HEADER_SHORTCUTS.valueLabel(parent.value))
    val defaultSpoken = defaultLabel + ", " + stringResource(settingSourceDescription(parent.source))
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    WhiteNoiseAlertDialog(
        onDismissRequest = {
            val chosen = draft
            request.onDismiss()
            if (chosen != request.explicit) request.onSelect(chosen)
        },
        modifier = Modifier.testTag("scoped_setting.${HEADER_SHORTCUTS.key.id}"),
        title = { Text(stringResource(HEADER_SHORTCUTS.title)) },
        text = {
            Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
                WhiteNoiseDialogChoiceRow(
                    title = defaultLabel,
                    selected = draft == null,
                    onClick = { draft = null },
                    enabled = acceptsInput,
                    accessibilityLabel = defaultSpoken,
                    trailing = { ScopedSourceIcon(parent.source, muted, Modifier.clearAndSetSemantics {}) },
                )
                offeredHeaderShortcuts(shown, request.appState?.ttsCanOfferPlayback ?: true).forEach { shortcut ->
                    val row = headerShortcutRow(shortcut)
                    WhiteNoiseDialogToggleRow(
                        title = stringResource(row.titleRes),
                        checked = shortcut in shown,
                        onCheckedChange = { draft = (draft ?: parent.value).toggled(shortcut) },
                        modifier = Modifier.testTag("chatHeader.${row.key}"),
                        control = DialogToggleControl.Checkbox,
                        enabled = acceptsInput,
                    )
                }
                Text(
                    text = stringResource(R.string.header_shortcuts_hint),
                    modifier = Modifier.padding(top = 16.dp),
                    color = muted,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, enabled = acceptsInput) { Text(stringResource(R.string.done)) }
        },
    )
}
