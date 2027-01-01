@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.scrollEdgeFade
import dev.ipf.whitenoise.android.ui.conversation.composer.repairComposerMentionEdit
import kotlinx.coroutines.flow.drop

/**
 * An outgoing translation the person changed by hand. It is current only for the draft [source] and language [target]
 * it was made or kept for. [open] is false once Translate was turned off, which sets the edit aside. A failed
 * retry leaves [retryFailure] set until the person keeps the edit or a new translation replaces it.
 */
internal data class ComposerTranslationEdit(
    val source: String,
    val target: String,
    val text: String,
    val open: Boolean = true,
    val retryFailure: ComposerTranslationRetryFailure? = null,
) {
    /** Whether this edit still belongs to exactly this [draft] and [language]. */
    fun matches(
        draft: String,
        language: String?,
    ): Boolean = source == draft && target == language
}

/** A failed retry holds the edit for review and scopes its recovery to that attempt. */
internal data class ComposerTranslationRetryFailure(
    val cause: TranslationFailure,
    val provider: TranslationProvider,
    val target: String,
    val installation: TranslationProviderInstallation?,
)

/** The hand-edited text of the top line, null while the engine's own text is shown, and what its controls do. */
internal data class ComposerTranslationEditing(
    val text: String? = null,
    val outdated: Boolean = false,
    val retryFailed: Boolean = false,
    val enabled: Boolean = true,
    val onChange: (String) -> Unit = {},
    val onFocused: () -> Unit = {},
    val onTranslateAgain: () -> Unit = {},
    val onKeep: () -> Unit = {},
)

/**
 * The outgoing [text] with a label that says "Will send" only while [sendable]. Tapping puts the cursor in it. Long
 * text scrolls inside the field and fades at its edges. Each change reaches [editing] before it is drawn, so Send
 * always delivers the text on screen. The field's state is not saved, because an unsent translation stays in memory.
 */
@Composable
internal fun ComposerTranslationField(
    text: String,
    sendable: Boolean,
    editing: ComposerTranslationEditing,
) {
    // The cursor starts at the front, because the field scrolls to it and long text has to show its beginning.
    val field = remember { TextFieldState(text, TextRange.Zero) }
    val scroll = rememberScrollState()
    val onChange by rememberUpdatedState(editing.onChange)
    val shown = remember { arrayOf(text) }
    SideEffect {
        if (shown[0] != text) {
            shown[0] = text
            if (field.text.toString() != text) field.showFromStart(text)
        }
    }
    // Undo skips the input transformation, so it is reported from here.
    LaunchedEffect(field) { snapshotFlow { field.text.toString() }.drop(1).collect { onChange(it) } }
    var focused by remember { mutableStateOf(false) }
    // A finished translation is announced once. While someone edits it, their keyboard already speaks each change.
    val announced = editing.text == null && !focused
    BasicTextField(
        state = field,
        modifier =
            Modifier
                .fillMaxWidth()
                .onFocusChanged {
                    if (it.isFocused && !focused) editing.onFocused()
                    focused = it.isFocused
                }.semantics { if (announced) liveRegion = LiveRegionMode.Polite }
                .testTag("composer.translation.text"),
        readOnly = !editing.enabled,
        inputTransformation = remember { InputTransformation { keepMentionsWhole().also { onChange(it) } } },
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        scrollState = scroll,
        decorator = { input ->
            Column {
                ComposerTranslationLabel(sendable, edited = editing.text != null)
                Box(Modifier.heightIn(max = FIELD_MAX_HEIGHT).scrollEdgeFade(scroll)) {
                    if (text.isEmpty()) {
                        Text(
                            stringResource(R.string.translation_composer_placeholder),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    input()
                }
            }
        },
    )
}

/** Shows [text], which did not come from this field, from its beginning. */
private fun TextFieldState.showFromStart(text: String) =
    edit {
        replace(0, length, text)
        selection = TextRange.Zero
    }

/** Deleting into a mention removes all of it, as in the composer's own editor. Returns the resulting text. */
private fun TextFieldBuffer.keepMentionsWhole(): String {
    val before = TextFieldValue(originalText.toString(), originalSelection)
    val proposed = TextFieldValue(asCharSequence().toString(), selection)
    val repaired = repairComposerMentionEdit(before, proposed, clampMentionSelection = false)
    if (repaired.text != proposed.text) {
        replace(0, length, repaired.text)
        selection = repaired.selection
    }
    return repaired.text
}

/** Says whether Send delivers the text below and whether the person edited it. */
@Composable
private fun ComposerTranslationLabel(
    sendable: Boolean,
    edited: Boolean,
) {
    val parts =
        listOfNotNull(
            stringResource(R.string.translation_composer_will_send).takeIf { sendable },
            stringResource(R.string.edited).takeIf { edited },
        )
    Text(
        parts.joinToString(" · "),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelSmall,
        modifier = Modifier.testTag("composer.translation.label"),
    )
}

/**
 * Why Send is off for an edited translation, with actions to translate the original again or keep the edit.
 * An edit that is ready to go shows nothing here.
 */
@Composable
internal fun ComposerTranslationEditNotice(
    editing: ComposerTranslationEditing,
    pending: Boolean,
    failure: TranslationFailure?,
) {
    val cleared = (editing.text ?: return).isBlank()
    val problem = failure.takeUnless { pending }
    val canKeep = (editing.outdated || editing.retryFailed || problem != null) && !cleared
    val message = composerEditStatus(pending, problem, editing.outdated && !cleared, rememberTranslationProvider())
    if (message == null && !canKeep && !cleared) return
    Column(Modifier.fillMaxWidth()) {
        if (message != null) {
            Text(
                stringResource(message),
                modifier =
                    Modifier
                        .semantics { liveRegion = LiveRegionMode.Polite }
                        .testTag("composer.translation.notice"),
                color = with(MaterialTheme.colorScheme) { if (problem != null) error else onSurfaceVariant },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (!pending && editing.enabled) {
            ComposerTranslationEditActions(editing, canKeep)
        }
    }
}

/** A pending retry takes precedence over a prior failure and the original's edit status. */
private fun composerEditStatus(
    pending: Boolean,
    failure: TranslationFailure?,
    outdated: Boolean,
    provider: TranslationProvider,
): Int? =
    when {
        pending -> R.string.translation_loading
        failure != null -> composerFailureResource(failure, provider)
        outdated -> R.string.translation_composer_outdated
        else -> null
    }

/** Translate again, and Keep edit while [canKeep]. Long labels wrap onto a second line. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ComposerTranslationEditActions(
    editing: ComposerTranslationEditing,
    canKeep: Boolean,
) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        if (canKeep) {
            TextButton(editing.onKeep, Modifier.testTag("composer.translation.keep")) {
                Text(stringResource(R.string.translation_composer_keep_edit))
            }
        }
        TextButton(editing.onTranslateAgain, Modifier.testTag("composer.translation.again")) {
            Text(stringResource(R.string.translation_composer_translate_again))
        }
    }
}

/** About four body lines; longer translations scroll inside the field. */
private val FIELD_MAX_HEIGHT = 96.dp
