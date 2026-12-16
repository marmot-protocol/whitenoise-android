@file:Suppress("FunctionNaming") // Compose entry points.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.COMPOSER_TOOLBAR
import dev.ipf.whitenoise.android.state.ComposerToolbarSettings
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingEditor
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseChoiceRow
import dev.ipf.whitenoise.android.ui.conversation.MeasuredPlaybackDialog
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarEditState
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerToolbarEditor
import dev.ipf.whitenoise.android.ui.conversation.composer.composerToolbarPreviewShortcuts
import dev.ipf.whitenoise.android.ui.group.chatSettingEditRequest
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags

private val DefaultRowInset = 12.dp

/**
 * The account and chat editor of the composer toolbar, a full page like the device one. Default follows the parent
 * toolbar; any change starts this level's own toolbar from the one shown, and each change saves right away. The page
 * opens in its own window, so it exposes its test tags itself.
 */
internal object ComposerToolbarLevelEditor : ScopedSettingEditor<ComposerToolbarSettings> {
    /** Names [value] by the number of buttons rendered in the toolbar preview. */
    @Composable
    override fun label(value: ComposerToolbarSettings): String {
        val count = composerToolbarButtonCount(value)
        return pluralStringResource(R.plurals.composer_toolbar_buttons_count, count, count)
    }

    /** Opens the toolbar editor in its own full-height window. */
    @Composable
    override fun Editor(request: ScopedSettingEditRequest<ComposerToolbarSettings>) {
        MeasuredPlaybackDialog(
            origin = null,
            onDismissRequest = request.onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            ComposerToolbarLevelPage(request, onClose = dismiss)
        }
    }
}

/** Customize composer inside a chat: this chat's own toolbar, whose Default follows the chat's account. */
@Composable
internal fun ChatComposerToolbarPage(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    onClose: () -> Unit,
) {
    ComposerToolbarLevelPage(appState.chatSettingEditRequest(controller, COMPOSER_TOOLBAR, onClose))
}

/**
 * The toolbar editor of one account or chat, with Default above it. Until this visit changes anything it follows the
 * committed choice, so a save that lands after the page opens is not undone by the next change. After Default, the
 * shown toolbar follows the parent until the next change.
 */
@Composable
internal fun ComposerToolbarLevelPage(
    request: ScopedSettingEditRequest<ComposerToolbarSettings>,
    onClose: () -> Unit = request.onDismiss,
) {
    val parent = request.parent
    var chosen by remember { mutableStateOf(false) }
    var chosenDefault by remember { mutableStateOf(false) }
    val inherits = if (chosen) chosenDefault else request.explicit == null
    val seed = request.explicit?.takeUnless { inherits } ?: parent.value
    var edited by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(ComposerToolbarEditState(seed)) }
    LaunchedEffect(seed) {
        if (!edited && edit.draft != seed.normalized()) edit = ComposerToolbarEditState(seed)
    }
    SettingsScaffold(
        title = stringResource(COMPOSER_TOOLBAR.title),
        onBack = onClose,
        modifier = Modifier.exposePerformanceTestTags().testTag("scoped_setting.${COMPOSER_TOOLBAR.key.id}"),
    ) {
        Column(Modifier.fillMaxSize()) {
            ComposerToolbarDefaultRow(parent, selected = inherits) {
                if (!inherits) {
                    chosen = true
                    chosenDefault = true
                    edited = false
                    edit = ComposerToolbarEditState(parent.value)
                    request.onSelect(null)
                }
            }
            ComposerToolbarEditor(
                state = edit,
                saving = false,
                onSave = { settings, done ->
                    chosen = true
                    chosenDefault = false
                    edited = true
                    request.onSelect(settings)
                    done(true)
                },
                onCancel = onClose,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** Draws the inherited toolbar choice and announces its source. */
@Composable
private fun ComposerToolbarDefaultRow(
    parent: ResolvedSetting<ComposerToolbarSettings>,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.setting_default_value, COMPOSER_TOOLBAR.valueLabel(parent.value))
    val spoken = label + ", " + stringResource(settingSourceDescription(parent.source))
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    WhiteNoiseChoiceRow(
        title = label,
        selected = selected,
        onClick = onClick,
        modifier = Modifier.padding(horizontal = DefaultRowInset).testTag("scoped_setting.default"),
        accessibilityLabel = spoken,
        trailing = { ScopedSourceIcon(parent.source, muted, Modifier.clearAndSetSemantics {}) },
    )
}

/** Counts visible preview shortcuts plus the voice button when it occupies Send's slot. */
internal fun composerToolbarButtonCount(
    value: ComposerToolbarSettings,
    gifSearchAvailable: Boolean = BuildConfig.WHITENOISE_GIPHY_API_KEY.isNotBlank(),
): Int {
    val voiceInSendSlot = if (value.voiceOnSend) 1 else 0
    return composerToolbarPreviewShortcuts(value, gifSearchAvailable).size + voiceInSendSlot
}
