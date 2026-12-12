@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppFont
import dev.ipf.whitenoise.android.state.AppFontScale
import dev.ipf.whitenoise.android.state.BubbleTheme
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberedClockTime
import dev.ipf.whitenoise.android.ui.conversation.messages.resolveBubblePresentationArgb

/** Four persistent choices reuse the app's existing scale owner and inherited system × app density. */
@Composable
internal fun FontSizeDialog(
    selected: AppFontScale,
    onSelect: (AppFontScale) -> Unit,
    onDismiss: () -> Unit,
    theme: BubbleTheme,
    mineArgb: Long?,
    otherArgb: Long?,
) {
    WhiteNoiseAlertDialog(
        modifier = Modifier.testTag("font_size.dialog"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.font_size)) },
        text = {
            Column(
                Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(stringResource(R.string.font_size_preview), style = MaterialTheme.typography.labelMedium)
                FontAppearanceSample(theme, mineArgb, otherArgb, Modifier.testTag("font_size.preview"))
                Column(Modifier.selectableGroup()) {
                    FontChoiceRows(AppFontScale.entries, selected, "font_size", onSelect) { scale ->
                        stringResource(scale.labelRes) to stringResource(scale.explanationRes)
                    }
                }
                Text(stringResource(R.string.appearance_font_size_help), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.done)) } },
        dismissButton = {
            FontResetButton(
                label = stringResource(R.string.font_scale_default),
                explanation = stringResource(R.string.explanation_appearance_font_size_reset),
                onReset = { onSelect(AppFontScale.Default) },
            )
        },
    )
}

/** Font choices reuse the same live theme sample and persistent preference owner as font size. */
@Composable
internal fun FontFamilyDialog(
    selected: AppFont,
    label: (AppFont) -> String,
    onSelect: (AppFont) -> Unit,
    onDismiss: () -> Unit,
    theme: BubbleTheme,
    mineArgb: Long?,
    otherArgb: Long?,
) {
    WhiteNoiseAlertDialog(
        modifier = Modifier.testTag("font_family.dialog"),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.app_font)) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.font_size_preview), style = MaterialTheme.typography.labelMedium)
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .testTag("font_family.preview.viewport")
                        .fadingVerticalScroll(rememberScrollState()),
                ) {
                    FontAppearanceSample(theme, mineArgb, otherArgb, Modifier.testTag("font_family.preview"))
                }
                Column(
                    Modifier
                        .weight(1f, fill = false)
                        .testTag("font_family.choices")
                        .fadingVerticalScroll(rememberScrollState())
                        .selectableGroup(),
                ) {
                    FontChoiceRows(AppFont.entries, selected, "font_family", onSelect) { font ->
                        val explanationRes =
                            if (font == AppFont.System) {
                                R.string.explanation_appearance_font_system
                            } else {
                                R.string.explanation_appearance_font_bundled
                            }
                        label(font) to stringResource(explanationRes)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("font_family.done")) {
                Text(stringResource(R.string.done))
            }
        },
        dismissButton = {
            FontResetButton(
                label = stringResource(R.string.appearance_font_system),
                explanation = stringResource(R.string.explanation_appearance_font_system),
                onReset = { onSelect(AppFont.System) },
                modifier = Modifier.testTag("font_family.system"),
            )
        },
    )
}

@Composable
private fun <T : Enum<T>> FontChoiceRows(
    entries: List<T>,
    selected: T,
    tagPrefix: String,
    onSelect: (T) -> Unit,
    describe: @Composable (T) -> Pair<String, String>,
) {
    entries.forEach { entry ->
        val (title, explanation) = describe(entry)
        WhiteNoiseDialogChoiceRow(
            title = title,
            selected = selected == entry,
            highlightSelected = false,
            onClick = { if (selected != entry) onSelect(entry) },
            modifier =
                Modifier
                    .testTag("$tagPrefix.${entry.name}")
                    .explainOnLongPress(Explanation(title, explanation)),
        )
    }
}

@Composable
private fun FontResetButton(
    label: String,
    explanation: String,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    TextButton(
        onClick = onReset,
        modifier = modifier.explainOnLongPress(Explanation(label, explanation)),
    ) {
        Text(label)
    }
}

/** Inert localized sample; inherits the current theme/font/density without applying scale a second time. */
@Composable
internal fun FontAppearanceSample(
    theme: BubbleTheme,
    mineArgb: Long?,
    otherArgb: Long?,
    modifier: Modifier,
) {
    val tokens = previewBubbleTokens()
    val amoled = theme == BubbleTheme.Amoled
    val bubble = { mine: Boolean, argb: Long? -> resolveBubblePresentationArgb(false, amoled, mine, argb, tokens) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PreviewBubble(
            text = stringResource(R.string.font_size_sample_received),
            presentation = bubble(false, otherArgb),
            mine = false,
            modifier = Modifier.align(Alignment.Start),
            time = rememberedClockTime(FONT_SAMPLE_RECEIVED_TIMESTAMP),
        )
        PreviewBubble(
            text = stringResource(R.string.font_size_sample_sent),
            presentation = bubble(true, mineArgb),
            mine = true,
            modifier = Modifier.align(Alignment.End),
            quote = stringResource(R.string.font_size_sample_quote),
            time = rememberedClockTime(FONT_SAMPLE_SENT_TIMESTAMP),
        )
    }
}

private const val FONT_SAMPLE_RECEIVED_TIMESTAMP = 38_520uL
private const val FONT_SAMPLE_SENT_TIMESTAMP = 38_580uL
