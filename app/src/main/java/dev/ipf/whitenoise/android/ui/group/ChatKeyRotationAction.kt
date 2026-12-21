@file:Suppress("FunctionNaming") // Compose functions use PascalCase.

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.canRotateEncryptionKeys
import dev.ipf.whitenoise.android.state.rotateEncryptionKeys
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

internal const val CHAT_KEY_ROTATION_TAG = "chat_info.rotate_encryption_keys"

/** Places the member's key refresh in the existing details mutation slot, with the shared error banner. */
@Composable
internal fun ChatKeyRotationGroup(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
) {
    val controller = inputs.sheets.controller
    val activeMutation by inputs.sheets.activeMutationState
    ChatKeyRotationGroupContent(
        eligible = controller.canRotateEncryptionKeys,
        mutationsBlocked = inputs.sheets.review.mutationsBlocked,
        activeMutation = activeMutation?.action,
        onRunMutation = { action ->
            actions.runMutation(
                action = action,
                mutation = { controller.rotateEncryptionKeys() },
            )
        },
    )
}

/** Wires group-details mutation gating and action dispatch to the rotation row. */
@Composable
internal fun ChatKeyRotationGroupContent(
    eligible: Boolean,
    mutationsBlocked: Boolean,
    activeMutation: GroupMutationAction?,
    onRunMutation: (GroupMutationAction) -> Unit,
) {
    if (!eligible) return
    ChatKeyRotationSection(
        enabled = !mutationsBlocked,
        inProgress = activeMutation == GroupMutationAction.RotateEncryptionKeys,
        onRotate = { onRunMutation(GroupMutationAction.RotateEncryptionKeys) },
    )
}

/** A quiet, non-destructive action with one merged accessibility node and the standard hold explanation. */
@Composable
internal fun ChatKeyRotationSection(
    enabled: Boolean,
    inProgress: Boolean,
    onRotate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val progressLabel = stringResource(R.string.button_in_progress)
    SettingsGroup(
        destination = "chat-settings",
        surface = "chat-encryption-keys",
        modifier = modifier.testTag("chat_info.encryption_keys"),
    ) {
        row("rotate_encryption_keys") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.chat_rotate_encryption_keys),
                subtitle = stringResource(R.string.chat_rotate_encryption_keys_subtitle),
                explanation = stringResource(R.string.explanation_chat_info_rotate_encryption_keys),
                onClick = onRotate,
                enabled = enabled && !inProgress,
                leading = { KeyRotationLeading(inProgress = inProgress) },
                modifier =
                    Modifier.testTag(CHAT_KEY_ROTATION_TAG).semantics {
                        if (inProgress) stateDescription = progressLabel
                    },
            )
        }
    }
}

/** Shows the neutral refresh icon or an inline spinner while a rotation is being scheduled. */
@Composable
private fun KeyRotationLeading(inProgress: Boolean) {
    if (inProgress) {
        CircularProgressIndicator(
            modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
            strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
        )
    } else {
        SettingsLeadingIcon(R.drawable.ic_refresh)
    }
}
