@file:Suppress("FunctionNaming", "MatchingDeclarationName") // Groups editor fields and Composable editor content.

package dev.ipf.whitenoise.android.ui.onboarding.setup

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingFindingFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ExactTextKeyboard
import dev.ipf.whitenoise.android.ui.common.RandomProfileNameButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField

private val EditorDisclosureMinTouchHeight = 48.dp

/** Text editing lives within one native editor revision; no private key or durable checkpoint is stored here. */
internal class SetupEditorFields(
    editor: SetupEditor,
) {
    val reads = TextFieldState(editor.reads)
    val writes = TextFieldState(editor.writes)
    val displayName = TextFieldState(editor.displayName)
    val about = TextFieldState(editor.about)

    /** Reads text synchronously on Save so the last IME edit cannot lag the controller's proposal request. */
    fun current(editor: SetupEditor): SetupEditor =
        editor.copy(
            reads = reads.text.toString(),
            writes = writes.text.toString(),
            displayName = displayName.text.toString(),
            about = about.text.toString(),
        )
}

/** Keeps the process-owned native editor updated between view recreations, without submitting any action. */
@Composable
internal fun rememberSetupEditorFields(
    owner: String?,
    editor: SetupEditor,
    onChange: (SetupEditor) -> Unit,
): SetupEditorFields {
    val fields = remember(owner, editor.revision, editor.step, editor.action) { SetupEditorFields(editor) }
    val currentEditor = rememberUpdatedState(editor)
    val currentOnChange = rememberUpdatedState(onChange)
    LaunchedEffect(fields) {
        snapshotFlow { fields.current(currentEditor.value) }.collect { updated ->
            if (updated != currentEditor.value) currentOnChange.value(updated)
        }
    }
    return fields
}

/** Prototype shared fields retain complete discovery/read/write capability lists and original metadata. */
@Composable
internal fun SetupEditorContent(
    editor: SetupEditor,
    fields: SetupEditorFields,
    busy: Boolean,
    randomName: (String?) -> String,
    findings: List<OnboardingFindingFfi> = emptyList(),
) {
    if (editor.action == OnboardingActionFfi.EDIT_PROFILE) {
        SetupProfileFields(fields, busy, randomName)
    } else {
        var advanced by remember(fields) { mutableStateOf(false) }
        val discovery = editor.action == OnboardingActionFfi.EDIT_DISCOVERY_RELAYS
        if (editor.action == OnboardingActionFfi.EDIT_RELAYS) {
            if (!editor.canEditRelayDeclaration) Text(stringResource(editor.relayEditHelp()))
            SetupRelayEditorRows(editor, fields, busy, findings)
            val addressState =
                stringResource(
                    if (advanced) R.string.onboarding_details_expanded else R.string.onboarding_details_collapsed,
                )
            Row(
                modifier =
                    Modifier
                        .defaultMinSize(minHeight = EditorDisclosureMinTouchHeight)
                        .clickable(role = Role.Button, onClick = { advanced = !advanced })
                        .testTag("setup.relay.edit_addresses")
                        .semantics { stateDescription = addressState },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.setup_edit_addresses),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (!editor.canEditRelayDeclaration) {
                editor.relayDeclaration?.let { SetupRelayRepairContent(it, findings) }
            }
        } else {
            Text(stringResource(R.string.setup_discovery_help))
        }
        if (discovery || advanced) SetupRelayAddressFields(editor, fields, busy, discovery)
    }
}

/** Existing multiline controls remain available for discovery and advanced relay edits. */
@Composable
private fun SetupRelayAddressFields(
    editor: SetupEditor,
    fields: SetupEditorFields,
    busy: Boolean,
    discovery: Boolean,
) {
    WhiteNoiseTextField(
        state = fields.reads,
        enabled = !busy && (editor.action != OnboardingActionFfi.EDIT_RELAYS || editor.canEditRelayDeclaration),
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 6),
        label = {
            Text(
                stringResource(
                    when {
                        discovery -> R.string.setup_discovery_list
                        editor.step == OnboardingStepFfi.INBOX_RELAYS -> R.string.setup_inbox_list
                        else -> R.string.setup_read_list
                    },
                ),
            )
        },
        keyboardOptions = ExactTextKeyboard,
        modifier = Modifier.fillMaxWidth().testTag("setup.editor.reads"),
    )
    if (editor.action == OnboardingActionFfi.EDIT_RELAYS && editor.step == OnboardingStepFfi.RELAYS) {
        WhiteNoiseTextField(
            state = fields.writes,
            enabled = !busy && editor.canEditRelayDeclaration,
            lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1, maxHeightInLines = 6),
            label = { Text(stringResource(R.string.setup_write_list)) },
            keyboardOptions = ExactTextKeyboard,
            modifier = Modifier.fillMaxWidth().testTag("setup.editor.writes"),
        )
    }
}

/** Preserves the existing profile fields and name suggestion action alongside the relay editor. */
@Composable
private fun SetupProfileFields(
    fields: SetupEditorFields,
    busy: Boolean,
    randomName: (String?) -> String,
) {
    WhiteNoiseTextField(
        state = fields.displayName,
        emojiAction = true,
        enabled = !busy,
        lineLimits = TextFieldLineLimits.SingleLine,
        label = { Text(stringResource(R.string.setup_display_name)) },
        trailingIcon = {
            RandomProfileNameButton(
                enabled = !busy,
                onClick = {
                    fields.displayName.setTextAndPlaceCursorAtEnd(randomName(fields.displayName.text.toString()))
                },
                modifier = Modifier.testTag("setup.profile.suggest_name"),
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )
    WhiteNoiseTextField(
        state = fields.about,
        emojiAction = true,
        enabled = !busy,
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 3, maxHeightInLines = 6),
        label = { Text(stringResource(R.string.setup_about)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Explains whether the current artifact can safely submit this exact declaration. */
private fun SetupEditor.relayEditHelp(): Int {
    if (canEditRelayDeclaration) return R.string.setup_repair_edit_unchanged
    return R.string.setup_repair_edit_unavailable
}
