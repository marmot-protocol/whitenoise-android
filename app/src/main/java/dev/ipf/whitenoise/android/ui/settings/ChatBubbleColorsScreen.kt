package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.BUBBLE_COLORS
import dev.ipf.whitenoise.android.state.BubbleColorPair
import dev.ipf.whitenoise.android.state.BubbleColors
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.bubbleColorsForDevice
import dev.ipf.whitenoise.android.state.updateDeviceBubbleColors
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.conversation.messages.BubblePresentation
import dev.ipf.whitenoise.android.ui.conversation.messages.BubblePresentationTokens
import dev.ipf.whitenoise.android.ui.conversation.messages.colorFromArgb
import dev.ipf.whitenoise.android.ui.conversation.messages.messageBubbleBorder
import dev.ipf.whitenoise.android.ui.conversation.messages.resolveBubblePresentationArgb
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/**
 * The device's bubble colours, from Appearance. Accounts and chats without their own colours follow them; Default
 * here is the theme's own fills.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ChatBubbleColorsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val device = appState.bubbleColorsForDevice()
    BubbleColorsPage(
        request =
            ScopedSettingEditRequest(
                explicit = device.explicitValue,
                parent = ResolvedSetting(BubbleColors.THEME, SettingSource.Factory, null),
                onDismiss = onBack,
                onSelect = appState::updateDeviceBubbleColors,
            ),
        destination = SettingsDetail.ChatBubbleColors,
    )
}

/**
 * One level's bubble colours for the current theme. Key the page by theme so a recreated window restores only a
 * draft for the theme it is showing.
 */
@Suppress("FunctionNaming")
@Composable
internal fun BubbleColorsPage(
    request: ScopedSettingEditRequest<BubbleColors>,
    destination: Any,
    modifier: Modifier = Modifier,
) {
    val theme = currentBubbleTheme()
    key(theme.name) {
        ThemeBubbleColorsPage(theme, request, destination, modifier)
    }
}

/** Saving picked colours changes this theme's pair. Saving Default clears this level's colours for every theme. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun ThemeBubbleColorsPage(
    theme: BubbleTheme,
    request: ScopedSettingEditRequest<BubbleColors>,
    destination: Any,
    modifier: Modifier,
) {
    val parent = request.parent.value.pair(theme)
    val initial = request.explicit?.pair(theme)
    // A new theme or stored value starts a fresh draft; local edits never leak between them.
    var custom by rememberSaveable(theme, initial, parent) { mutableStateOf(initial != null) }
    var mine by rememberSaveable(theme, initial, parent) { mutableStateOf((initial ?: parent).mine) }
    var other by rememberSaveable(theme, initial, parent) { mutableStateOf((initial ?: parent).other) }
    var revision by rememberSaveable(theme, initial, parent) { mutableIntStateOf(0) }
    var mineValid by rememberSaveable(theme, initial, parent) { mutableStateOf(true) }
    var otherValid by rememberSaveable(theme, initial, parent) { mutableStateOf(true) }
    val draft = BubbleColorPair(mine, other).takeIf { custom }
    val fills = themeBubbleFills(theme)
    SettingsScaffold(
        title = stringResource(R.string.chat_bubble_colors),
        onBack = request.onDismiss,
        modifier = modifier,
        bottomBar = {
            BubbleColorsSaveButton(enabled = draft != initial && mineValid && otherValid) {
                request.onSelect(draft?.let { (request.explicit ?: request.parent.value).with(theme, it) })
                request.onDismiss()
            }
        },
    ) {
        SettingsList {
            item(key = "default") {
                BubbleColorsDefaultRow(request.parent, selected = !custom) {
                    custom = false
                    mine = parent.mine
                    other = parent.other
                    mineValid = true
                    otherValid = true
                    revision++
                }
            }
            stickyHeader {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                    SettingsGroup {
                        row("preview") { context ->
                            SettingsGroupPanel(context) {
                                BubblePreview(theme, mine, other, Modifier.padding(16.dp))
                            }
                        }
                    }
                }
            }
            item { SettingsSection(stringResource(R.string.bubble_my_messages)) }
            item {
                SettingsGroup(destination = destination, surface = "bubble-color-editor") {
                    row("mine") { context ->
                        SettingsGroupPanel(context) {
                            key(revision) {
                                FullSpectrumColorPicker(
                                    selectedArgb = mine,
                                    fallbackArgb = fills.mine,
                                    onColorSelected = {
                                        mine = it
                                        custom = true
                                    },
                                    onValidityChanged = { mineValid = it },
                                    modifier = Modifier.padding(16.dp).testTag("bubble_colors.mine.picker"),
                                )
                            }
                        }
                    }
                }
            }
            item { SettingsSection(stringResource(R.string.bubble_other_messages)) }
            item {
                SettingsGroup {
                    row("other") { context ->
                        SettingsGroupPanel(context) {
                            key(revision) {
                                FullSpectrumColorPicker(
                                    selectedArgb = other,
                                    fallbackArgb = fills.other,
                                    onColorSelected = {
                                        other = it
                                        custom = true
                                    },
                                    onValidityChanged = { otherValid = it },
                                    modifier = Modifier.padding(16.dp).testTag("bubble_colors.other.picker"),
                                )
                            }
                        }
                    }
                }
            }
            item { SettingsExplainer(bubbleColorsDetail(theme)) }
        }
    }
}

/** Default, first: it follows [parent], whose colours and level the row names. */
@Suppress("FunctionNaming")
@Composable
private fun BubbleColorsDefaultRow(
    parent: ResolvedSetting<BubbleColors>,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val label = stringResource(R.string.setting_default_value, BUBBLE_COLORS.valueLabel(parent.value))
    val spoken = label + ", " + stringResource(settingSourceDescription(parent.source))
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    SettingsGroup {
        row("default") { context ->
            SettingsGroupPanel(context) {
                WhiteNoiseDialogChoiceRow(
                    title = label,
                    selected = selected,
                    onClick = onClick,
                    modifier = Modifier.testTag("bubble_colors.default"),
                    accessibilityLabel = spoken,
                    trailing = { ScopedSourceIcon(parent.source, muted, Modifier.clearAndSetSemantics {}) },
                )
            }
        }
    }
}

/** Commits the pair only when both pickers are valid and at least one choice changed. */
@Suppress("FunctionNaming")
@Composable
private fun BubbleColorsSaveButton(
    enabled: Boolean,
    onSave: () -> Unit,
) {
    SettingsBottomAction {
        WhiteNoiseButton(
            onClick = onSave,
            enabled = enabled,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("bubble_colors.save")
                    .explainOnLongPress(
                        Explanation(
                            stringResource(R.string.save),
                            stringResource(R.string.explanation_appearance_bubble_colors_save),
                        ),
                    ),
        ) { Text(stringResource(R.string.save)) }
    }
}

/** Explains filled colours in Light and Dark and border colours in AMOLED. */
@Composable
private fun bubbleColorsDetail(theme: BubbleTheme): String =
    if (theme == BubbleTheme.Amoled) {
        stringResource(R.string.chat_bubble_colors_global_amoled_detail)
    } else {
        stringResource(R.string.chat_bubble_colors_global_detail, stringResource(theme.labelRes))
    }

/** Received bubble at the start, then the sent bubble at the end, coloured exactly as a real chat would. */
@Suppress("FunctionNaming")
@Composable
private fun BubblePreview(
    theme: BubbleTheme,
    mineArgb: Long?,
    otherArgb: Long?,
    modifier: Modifier = Modifier,
) {
    val tokens = previewBubbleTokens()
    val amoled = theme == BubbleTheme.Amoled
    val other = resolveBubblePresentationArgb(deleted = false, amoled = amoled, mine = false, otherArgb, tokens)
    val mine = resolveBubblePresentationArgb(deleted = false, amoled = amoled, mine = true, mineArgb, tokens)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PreviewBubble(
            text = stringResource(R.string.bubble_preview_other),
            presentation = other,
            mine = false,
            modifier = Modifier.align(Alignment.Start).testTag("bubble_colors.other.preview"),
        )
        PreviewBubble(
            text = stringResource(R.string.bubble_preview_mine),
            presentation = mine,
            mine = true,
            modifier = Modifier.align(Alignment.End).testTag("bubble_colors.mine.preview"),
        )
    }
}

/** Preview bubble in the editor. */
@Suppress("FunctionNaming")
@Composable
internal fun PreviewBubble(
    text: String,
    presentation: BubblePresentation,
    mine: Boolean,
    modifier: Modifier,
    quote: String? = null,
    time: String? = null,
) {
    Surface(
        modifier = modifier,
        color = colorFromArgb(presentation.backgroundArgb),
        contentColor = colorFromArgb(presentation.contentArgb),
        border =
            messageBubbleBorder(
                highlighted = false,
                mine = mine,
                customBorderArgb = presentation.borderOverrideArgb,
            ),
        shape = MaterialTheme.shapes.large,
    ) {
        // Like real message bodies, sample text takes its direction from its content, so an RTL layout
        // mirrors the bubble without reordering an English sentence's punctuation or clock time.
        if (quote == null && time == null) {
            Text(
                text,
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
        } else {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                val typography = MaterialTheme.typography
                if (quote != null) Text(quote, style = typography.bodySmall.copy(textDirection = TextDirection.Content))
                Text(text, style = typography.bodyLarge.copy(textDirection = TextDirection.Content))
                if (time != null) Text(time, style = typography.labelSmall.copy(textDirection = TextDirection.Content))
            }
        }
    }
}

/** The theme roles a real message bubble resolves against, so the preview and the chat agree. */
@Composable
internal fun previewBubbleTokens(): BubblePresentationTokens {
    val scheme = MaterialTheme.colorScheme
    return BubblePresentationTokens(
        errorBackgroundArgb = scheme.errorContainer.toOpaqueArgb(),
        errorContentArgb = scheme.onErrorContainer.toOpaqueArgb(),
        surfaceBackgroundArgb = scheme.surfaceVariant.toOpaqueArgb(),
        surfaceContentArgb = scheme.onSurfaceVariant.toOpaqueArgb(),
        mineBackgroundArgb = scheme.primaryContainer.toOpaqueArgb(),
        mineContentArgb = scheme.onPrimaryContainer.toOpaqueArgb(),
        mentionAccentArgb = scheme.primary.toOpaqueArgb(),
    )
}

/** Where each picker starts when no colour is saved: theme fills or AMOLED directional outlines. */
@Composable
private fun themeBubbleFills(theme: BubbleTheme): BubbleColorDefaults {
    val scheme = MaterialTheme.colorScheme
    return BubbleColorDefaults(
        mine =
            if (theme == BubbleTheme.Amoled) {
                scheme.primary.toOpaqueArgb()
            } else {
                scheme.primaryContainer.toOpaqueArgb()
            },
        other =
            if (theme == BubbleTheme.Amoled) {
                scheme.onSurface
                    .copy(alpha = 0.7f)
                    .compositeOver(Color.Black)
                    .toOpaqueArgb()
            } else {
                scheme.surfaceVariant.toOpaqueArgb()
            },
    )
}

/** The theme's own bubble fills, where a picker starts when nothing is saved. */
private data class BubbleColorDefaults(
    val mine: Long,
    val other: Long,
)
