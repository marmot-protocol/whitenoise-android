package dev.ipf.whitenoise.android.ui.common

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme

internal object ChoiceDialogDefaults {
    /** AlertDialog owns a 24 dp content inset; rows extend 16 dp into it and keep an 8 dp gutter. */
    val RowOverhang = 16.dp

    /** Material's minimum two-line list row height keeps every choice a comfortable target. */
    val RowMinHeight = 56.dp

    /** Vertical breathing room around a choice's text inside the 56 dp minimum. */
    val RowTextPadding = 8.dp

    /** One form-field gap between supporting copy and the choices. */
    val SupportingSpacing = 16.dp

    /** AMOLED has no tonal surfaces, so the selected row uses a faint content-colour wash instead. */
    const val AmoledSelectionAlpha = 0.16f
}

/**
 * Dialog of radio choices. Selecting a value applies it through [onSelect] and the caller
 * closes the dialog; Cancel only dismisses. [label] and [labelFontFamily] receive resolved values so
 * callers precompute localized strings and preview typefaces in composition. [trailing] draws an optional cue after a
 * choice's text and [accessibilityLabel] replaces what TalkBack reads for that choice.
 * [introductoryText] appears before the choices in visual and accessibility order. [rowModifier] identifies a choice.
 * [highlightSelected] adds a fill behind the selected row alongside its indicator. Turn off [allowReselect] to
 * mark the current value with a static check and make the other choices plain rows.
 */
@Composable
internal fun <T> ChoiceDialog(
    title: String,
    values: List<T>,
    selected: T?,
    label: (T) -> String,
    onDismiss: () -> Unit,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    labelFontFamily: (T) -> FontFamily? = { null },
    supportingText: String? = null,
    subtitle: (T) -> String? = { null },
    trailing: (T) -> (@Composable () -> Unit)? = { null },
    accessibilityLabel: (T) -> String? = { null },
    introductoryText: String? = null,
    rowModifier: (T) -> Modifier = { Modifier },
    highlightSelected: Boolean = true,
    allowReselect: Boolean = true,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        modifier = modifier,
        title = { Text(title) },
        text = {
            Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
                if (introductoryText != null) {
                    Text(
                        text = introductoryText,
                        modifier = Modifier.padding(bottom = ChoiceDialogDefaults.SupportingSpacing),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Column(Modifier.fillMaxWidth().selectableGroup()) {
                    values.forEach { value ->
                        WhiteNoiseDialogChoiceRow(
                            title = label(value),
                            selected = value == selected,
                            onClick =
                                if (value != selected || allowReselect) {
                                    { closeNow { onSelect(value) } }
                                } else {
                                    null
                                },
                            enabled = acceptsInput,
                            fontFamily = labelFontFamily(value),
                            modifier = rowModifier(value),
                            subtitle = subtitle(value),
                            accessibilityLabel = accessibilityLabel(value),
                            highlightSelected = highlightSelected,
                            showRadioIndicator = allowReselect,
                            trailing = trailing(value),
                        )
                    }
                }
                if (supportingText != null) {
                    Text(
                        text = supportingText,
                        modifier = Modifier.padding(top = ChoiceDialogDefaults.SupportingSpacing),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss, enabled = acceptsInput) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/**
 * Extends the shared choice row into the dialog content padding, leaving an 8 dp gutter. [trailing] is an optional
 * separate action at the row's end, such as a preview button; it keeps its own target and label.
 */
@Composable
internal fun WhiteNoiseDialogChoiceRow(
    title: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    fontFamily: FontFamily? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    accessibilityLabel: String? = null,
    highlightSelected: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
    showRadioIndicator: Boolean = true,
) {
    WhiteNoiseChoiceRow(
        title = title,
        selected = selected,
        onClick = onClick,
        modifier = Modifier.dialogRowOverhang().then(modifier),
        fontFamily = fontFamily,
        subtitle = subtitle,
        enabled = enabled,
        accessibilityLabel = accessibilityLabel,
        highlightSelected = highlightSelected,
        horizontalContentPadding = ChoiceDialogDefaults.RowOverhang,
        trailing = trailing,
        showRadioIndicator = showRadioIndicator,
    )
}

/**
 * A rounded choice with wrapping text and one radio accessibility target across the whole row. [leading] is an
 * optional decorative cue drawn between the radio and the text, such as a language flag; it stays out of semantics.
 * [trailing] is an optional separate action after the text, such as a preview button, with its own target and label.
 * [horizontalContentPadding] is inside the selection shape. The parent owns any gutter outside the row.
 * [showRadioIndicator] controls the decorative radio. A selected row without a click action shows a static check.
 */
@Composable
internal fun WhiteNoiseChoiceRow(
    title: String,
    selected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    fontFamily: FontFamily? = null,
    subtitle: String? = null,
    enabled: Boolean = true,
    accessibilityLabel: String? = null,
    highlightSelected: Boolean = true,
    horizontalContentPadding: Dp = Dimens.spaceLg,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    showRadioIndicator: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    val radioChoice =
        onClick?.let { Modifier.selectable(selected, enabled, Role.RadioButton, onClick = it) }
            ?: Modifier.semantics(mergeDescendants = true) { this.selected = selected }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .heightIn(min = ChoiceDialogDefaults.RowMinHeight)
                .whiteNoiseDialogSelection(selected && enabled && highlightSelected)
                .then(radioChoice)
                .then(
                    if (accessibilityLabel == null) {
                        Modifier
                    } else {
                        Modifier.semantics(mergeDescendants = true) { contentDescription = accessibilityLabel }
                    },
                ).padding(horizontal = horizontalContentPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            onClick == null && selected -> Icon(painterResource(R.drawable.ic_check), contentDescription = null)
            showRadioIndicator ->
                RadioButton(
                    selected = selected,
                    onClick = null,
                    enabled = enabled,
                    modifier = Modifier.clearAndSetSemantics {},
                )
            else -> Spacer(Modifier.width(Dimens.spaceXl))
        }
        if (leading != null) {
            Box(Modifier.padding(start = Dimens.spaceLg).clearAndSetSemantics {}) { leading() }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = Dimens.spaceLg)
                .padding(vertical = ChoiceDialogDefaults.RowTextPadding),
        ) {
            EmojiLabel(
                text = title,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge.merge(TextStyle(fontFamily = fontFamily)),
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        trailing?.invoke()
    }
}

/** The decorative control a [WhiteNoiseDialogToggleRow] draws; the row itself carries the matching role. */
internal enum class DialogToggleControl(
    val role: Role,
) {
    Switch(Role.Switch),
    Checkbox(Role.Checkbox),
}

/**
 * The on/off counterpart of [WhiteNoiseDialogChoiceRow]: the same dialog-owned insets, minimum height, type and
 * selected fill, a trailing switch or check box that stays decorative, and one toggle target for the whole row.
 * [subtitleMaxLines] and [subtitleOverflow] let a row keep a long file name on one line; holding a row with
 * [explanation] explains [title].
 */
@Composable
internal fun WhiteNoiseDialogToggleRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    control: DialogToggleControl = DialogToggleControl.Switch,
    subtitle: String? = null,
    subtitleMaxLines: Int = Int.MAX_VALUE,
    subtitleOverflow: TextOverflow = TextOverflow.Clip,
    enabled: Boolean = true,
    explanation: String? = null,
) {
    Row(
        modifier =
            Modifier
                .dialogRowOverhang()
                .then(modifier)
                .heightIn(min = ChoiceDialogDefaults.RowMinHeight)
                .whiteNoiseDialogSelection(checked && enabled)
                .explainOnLongPress(explanation?.let { Explanation(title, it) })
                .toggleable(checked, enabled = enabled, role = control.role, onValueChange = onCheckedChange)
                .padding(horizontal = ChoiceDialogDefaults.RowOverhang),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ChoiceDialogDefaults.RowOverhang),
    ) {
        Column(Modifier.weight(1f).padding(vertical = ChoiceDialogDefaults.RowTextPadding)) {
            Text(
                text = title,
                color =
                    if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                style = MaterialTheme.typography.bodyLarge,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = subtitleMaxLines,
                    overflow = subtitleOverflow,
                )
            }
        }
        val silent = Modifier.clearAndSetSemantics {}
        when (control) {
            DialogToggleControl.Switch -> {
                Switch(checked, onCheckedChange = null, enabled = enabled, modifier = silent)
            }
            DialogToggleControl.Checkbox -> {
                WhiteNoiseSelectionCheckbox(checked = checked, enabled = enabled)
            }
        }
    }
}

/** Shared boundary for the selected fill and native input feedback in modal option rows. */
@Composable
internal fun Modifier.whiteNoiseDialogSelection(selected: Boolean): Modifier =
    clip(MaterialTheme.shapes.large).background(if (selected) dialogSelectionColor() else Color.Transparent)

/**
 * The selected choice fill. App dialogs and sheets sit on `surfaceContainerLow`, so the tonal fill is the highest
 * container; the black AMOLED canvas has no tonal steps and uses a faint content wash instead.
 */
@Composable
private fun dialogSelectionColor(): Color =
    if (isAmoledSurfaceTheme()) {
        MaterialTheme.colorScheme.onSurface.copy(alpha = ChoiceDialogDefaults.AmoledSelectionAlpha)
    } else {
        MaterialTheme.colorScheme.surfaceContainerHighest
    }

/**
 * Material alert dialog on the prototype's dialog surface: low container, variant body text, an AMOLED outline, and
 * the lowest container for any text field inside. A nested step can handle Back and outside taps with
 * [onDismissStep] while the window stays open. Change [closeKey] to withdraw a pending answer.
 */
@Composable
internal fun WhiteNoiseAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable PopupSurfaceMotion.() -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable PopupSurfaceMotion.() -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable PopupSurfaceMotion.() -> Unit)? = null,
    dismissEnabled: () -> Boolean = { true },
    onDismissStart: () -> Unit = {},
    ownerKey: Any? = LocalSettingsCardMorph.current,
    source: PopupSourceActivation? = null,
    properties: DialogProperties = DialogProperties(),
    presentationReady: Boolean = true,
    closeKey: Any? = Unit,
    onDismissStep: (() -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val outline = amoledOutlineBorder()
    CompositionLocalProvider(LocalWhiteNoiseTextFieldContainerColor provides scheme.surfaceContainerLowest) {
        AnimatedAlertDialog(
            onDismissRequest = onDismissRequest,
            dismissEnabled = dismissEnabled,
            onDismissStart = onDismissStart,
            ownerKey = ownerKey,
            source = source,
            border = outline,
            presentationReady = presentationReady,
            closeKey = closeKey,
            onDismissStep = onDismissStep,
            confirmButton = confirmButton,
            modifier = modifier.exposePerformanceTestTags(),
            dismissButton = dismissButton,
            icon = icon,
            title = title,
            text = text,
            properties = properties,
            containerColor = scheme.surfaceContainerLow,
            iconContentColor = scheme.onSurfaceVariant,
            titleContentColor = scheme.onSurface,
            textContentColor = scheme.onSurfaceVariant,
        )
    }
}

/** The dialog surface every White Noise dialog sits on, for content that lays out its own actions. */
@Composable
internal fun WhiteNoiseDialogSurface(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = AlertDialogDefaults.shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = AlertDialogDefaults.TonalElevation,
        border = amoledOutlineBorder(),
        content = content,
    )
}

/** One option in a speech picker: its own label, selected state, availability reason and action. */
internal data class SpeechChoice(
    val title: String,
    val selected: Boolean,
    val subtitle: String? = null,
    val enabled: Boolean = true,
    val accessibilityLabel: String? = null,
    val keepOpen: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * An editor that [SpeechChoiceDialog] shows in place of its rows, such as the custom speech rate: [title] replaces
 * the dialog title, [content] is the editor, [confirm] applies it, and Back (the button or system Back) runs
 * [onBack] to return to the rows. No second dialog opens (docs/ui-patterns.md, single-choice pickers).
 */
internal class SpeechChoiceEditor(
    val title: String,
    val onBack: () -> Unit,
    val content: @Composable PopupSurfaceMotion.() -> Unit,
    val confirm: @Composable PopupSurfaceMotion.() -> Unit,
)

/**
 * Dialog of speech options. Unlike [ChoiceDialog] each row carries its own availability and action, because an
 * engine or voice can be listed while it cannot be chosen (not installed, network-only, ambiguous identity). A tap
 * applies and closes, except a [SpeechChoice.keepOpen] row, which opens [editor] in the same dialog.
 */
@Suppress("LongMethod")
@Composable
internal fun SpeechChoiceDialog(
    title: String,
    choices: List<SpeechChoice>,
    onDismiss: () -> Unit,
    editor: SpeechChoiceEditor? = null,
) {
    // The dialog keeps its first dismissal check, so the check reads the current editor, not the first one.
    val currentEditor by rememberUpdatedState(editor)
    // Held outside the editor branch, so Back from the editor returns to the rows where they were.
    val choicesScroll = rememberScrollState()
    val rows = remember { SpeechChoiceRows() }
    val density = LocalDensity.current
    val budget = with(density) { SpeechChoiceDialogMaxHeight.roundToPx() }
    val peek = with(density) { SpeechChoicePeek.roundToPx() }
    val listHeight =
        with(density) { choiceListHeightCap(rows.bounds.filterKeys { it < choices.size }.values, budget, peek).toDp() }
    val hasPlacedRows = editor != null || choices.isEmpty() || rows.placed(choices.size) != null
    var listMeasured by remember { mutableStateOf(hasPlacedRows) }
    if (!listMeasured && hasPlacedRows) listMeasured = true
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        // With the editor open, Back returns to the rows rather than closing the dialog.
        dismissEnabled = { currentEditor == null },
        presentationReady = listMeasured,
        title = { Text(editor?.title ?: title) },
        text = {
            if (editor != null) BackHandler(onBack = editor.onBack)
            SpeechChoiceDialogBody(
                choices = choices,
                editor = editor,
                choicesScroll = choicesScroll,
                rows = rows,
                budget = budget,
                peek = peek,
                listHeight = listHeight,
            )
        },
        confirmButton = {
            if (editor != null) {
                editor.confirm(this)
            } else {
                TextButton(onClick = dismiss, enabled = acceptsInput) { Text(stringResource(R.string.cancel)) }
            }
        },
        dismissButton =
            editor?.let {
                {
                    TextButton(
                        onClick = it.onBack,
                        enabled = acceptsInput,
                        modifier = Modifier.testTag("speech.editor.back"),
                    ) { Text(stringResource(R.string.back)) }
                }
            },
    )
}

/**
 * The catalog form of [SpeechChoiceDialog] for a list someone browses, such as the read-aloud voices: the same
 * choices on a [WhiteNoiseChoicePage] with Back, where a tap runs the choice and returns to the opener. Rows keep
 * the dialog's `speech.choice.<index>` tags.
 */
@Composable
internal fun SpeechChoicePage(
    title: String,
    choices: List<SpeechChoice>,
    onDismiss: () -> Unit,
) {
    WhiteNoiseChoicePage(
        title = title,
        choices =
            choices.map { choice ->
                WhiteNoisePageChoice(
                    value = choice,
                    title = choice.title,
                    subtitle = choice.subtitle,
                    accessibilityLabel = choice.accessibilityLabel,
                    enabled = choice.enabled,
                )
            },
        selected = choices.firstOrNull { it.selected },
        onSelect = { it.onClick() },
        onDismiss = onDismiss,
        rowTag = { index, _ -> "speech.choice.$index" },
    )
}

private val SpeechChoiceDialogMaxHeight = 400.dp

/** Prototype check row for dialogs: dialog-owned insets, one toggle target, the checkbox itself silent. */
@Composable
fun WhiteNoiseDialogCheckRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = DialogCheckRowMinHeight)
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .toggleable(checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .padding(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
    ) {
        leadingIcon?.invoke()
        EmojiLabel(
            title,
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
        )
        WhiteNoiseSelectionCheckbox(checked = checked)
    }
}

private val DialogCheckRowMinHeight = 56.dp
