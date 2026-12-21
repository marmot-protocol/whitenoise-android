@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HEADER_SHORTCUTS
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.HeaderShortcutListCodec
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.state.toggled
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags

/**
 * The account and chat editor of the header shortcut list. Default follows the parent list, and toggling a
 * shortcut starts this level's own list from the one shown. Save applies the draft and Back discards it.
 */
internal object HeaderShortcutsEditor : ScopedSettingEditor<List<HeaderShortcut>> {
    /** Names a shortcut list by its size, including a separate label for an empty list. */
    @Composable
    override fun label(value: List<HeaderShortcut>): String =
        if (value.isEmpty()) {
            stringResource(R.string.header_shortcuts_none)
        } else {
            pluralStringResource(R.plurals.header_shortcuts_count, value.size, value.size)
        }

    /** Opens the editor of the selected account or chat. */
    @Composable
    override fun Editor(request: ScopedSettingEditRequest<List<HeaderShortcut>>) {
        var draft by rememberSaveable(stateSaver = HeaderShortcutDraftSaver) {
            mutableStateOf<List<HeaderShortcut>?>(null)
        }
        var edited by rememberSaveable { mutableStateOf(false) }
        val selected = if (edited) draft else request.explicit
        MeasuredPlaybackDialog(
            origin = null,
            onDismissRequest = request.onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            HeaderShortcutsPage(
                request = request,
                selected = selected,
                enabled = acceptsInput,
                onBack = dismiss,
                onSave = {
                    val saved = draft
                    if (acceptsInput && edited && saved != request.explicit) {
                        close {
                            request.onDismiss()
                            request.onSelect(saved)
                        }
                    }
                },
                onDefault = {
                    draft = null
                    edited = true
                },
                onToggle = { shortcut ->
                    // Re-read the draft so two quick toggles both contribute to the saved order.
                    val current = if (edited) draft else request.explicit
                    draft = (current ?: request.parent.value).toggled(shortcut)
                    edited = true
                },
            )
        }
    }
}

/** Keeps an edited list, including an explicit empty one, across Activity recreation; Default needs no entry. */
private val HeaderShortcutDraftSaver =
    Saver<List<HeaderShortcut>?, String>(
        save = { draft -> draft?.let(HeaderShortcutListCodec::encode) },
        restore = HeaderShortcutListCodec::decode,
    )

/** Shows the inherited choice and the shortcuts in the draft or inherited list being previewed. */
@Suppress("LongParameterList")
@Composable
private fun HeaderShortcutsPage(
    request: ScopedSettingEditRequest<List<HeaderShortcut>>,
    selected: List<HeaderShortcut>?,
    enabled: Boolean,
    onBack: () -> Unit,
    onSave: () -> Unit,
    onDefault: () -> Unit,
    onToggle: (HeaderShortcut) -> Unit,
) {
    SettingsScaffold(
        title = stringResource(HEADER_SHORTCUTS.title),
        onBack = onBack,
        modifier = Modifier.exposePerformanceTestTags().testTag("scoped_setting.${HEADER_SHORTCUTS.key.id}"),
        topBarActions = {
            TextButton(
                onClick = onSave,
                enabled = enabled && selected != request.explicit,
                modifier = Modifier.testTag("chatHeader.save"),
            ) { Text(stringResource(R.string.save)) }
        },
    ) {
        SettingsList {
            item(key = "default") {
                SettingsGroup {
                    row("default") { context ->
                        SettingsChoice(
                            context = context,
                            title = scopedDefaultTitle(request.level),
                            selected = selected == null,
                            onClick = onDefault,
                            modifier = Modifier.testTag("scoped_setting.default"),
                            subtitle = HEADER_SHORTCUTS.valueLabel(request.parent.value),
                            enabled = enabled,
                        )
                    }
                }
            }
            if (request.customizedChats > 0) {
                item(key = "customizedChats") {
                    val count = request.customizedChats
                    SettingsExplainer(pluralStringResource(R.plurals.setting_customized_in_chats, count, count))
                }
            }
            item(key = "shortcuts") {
                HeaderShortcutChoices(
                    shown = selected ?: request.parent.value,
                    readAloudAvailable = request.appState?.ttsCanOfferPlayback ?: true,
                    enabled = enabled,
                    onToggle = onToggle,
                )
            }
            item(key = "orderingHint") { SettingsExplainer(stringResource(R.string.header_shortcuts_hint)) }
        }
    }
}

/** Keeps Read aloud offered while checked so it can still be removed without a usable speech engine. */
@Composable
private fun HeaderShortcutChoices(
    shown: List<HeaderShortcut>,
    readAloudAvailable: Boolean,
    enabled: Boolean,
    onToggle: (HeaderShortcut) -> Unit,
) {
    SettingsGroup {
        for (shortcut in offeredHeaderShortcuts(shown, readAloudAvailable)) {
            val shortcutRow = headerShortcutRow(shortcut)
            row(shortcutRow.key) { context ->
                SettingsCheckbox(
                    context = context,
                    title = stringResource(shortcutRow.titleRes),
                    checked = shortcut in shown,
                    onCheckedChange = { onToggle(shortcut) },
                    modifier = Modifier.testTag("chatHeader.${shortcutRow.key}"),
                    explanation = stringResource(shortcutRow.explanationRes),
                    enabled = enabled,
                    leading = { SettingsLeadingIcon(shortcutRow.iconRes) },
                )
            }
        }
    }
}
