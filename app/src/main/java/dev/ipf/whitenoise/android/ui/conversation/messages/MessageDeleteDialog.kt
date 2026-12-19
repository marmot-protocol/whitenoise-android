package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MessageDeleteCapability
import dev.ipf.whitenoise.android.state.automaticMediaBlockedByPendingInvite
import dev.ipf.whitenoise.android.state.dmPeerBlocked
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.conversation.BatchDeleteBreakdown

/**
 * Which supporting copy the unified delete dialog shows. Pure so the
 * copy-selection policy is unit-testable next to the capability matrix.
 */
internal enum class MessageDeleteSupportingCopy {
    /** Names the other group member in the title and explains the offered scopes. */
    MODERATOR_REMOVAL,

    /** Both scopes offered; the copy explains the device/everyone split. */
    SCOPE_CHOICE,

    /** Only local removal offered; the copy says others still see it. */
    LOCAL_ONLY,
}

/**
 * Preserves the controller's local deletion capability for retained history, including blocked DMs.
 * Pending invite previews cannot delete a message. Delete for everyone requires a writable chat.
 */
internal fun messageBubbleDeleteCapability(
    controller: ConversationController,
    record: AppMessageRecordFfi,
    alreadyDeleted: Boolean,
    optimisticKeyOverride: String?,
    readOnly: Boolean,
    restrictLocalActions: Boolean,
): MessageDeleteCapability {
    if (controller.automaticMediaBlockedByPendingInvite || (restrictLocalActions && !controller.dmPeerBlocked)) {
        return MessageDeleteCapability(canDeleteForMe = false, canDeleteForEveryone = false)
    }
    val capability =
        controller.deleteCapabilityFor(
            record,
            alreadyDeleted = alreadyDeleted,
            optimisticKeyOverride = optimisticKeyOverride,
        )
    return if (readOnly) capability.copy(canDeleteForEveryone = false) else capability
}

internal fun messageDeleteSupportingCopy(
    capability: MessageDeleteCapability,
    mine: Boolean,
): MessageDeleteSupportingCopy =
    when {
        capability.canDeleteForEveryone && !mine -> MessageDeleteSupportingCopy.MODERATOR_REMOVAL
        capability.canDeleteForEveryone -> MessageDeleteSupportingCopy.SCOPE_CHOICE
        else -> MessageDeleteSupportingCopy.LOCAL_ONLY
    }

/**
 * Shows the scopes permitted by [capability]. The caller rechecks them when
 * submitting. A publish disables both destructive choices while leaving the
 * dialog dismissible, since the mutation survives dismissal.
 */
@Composable
@Suppress("FunctionNaming")
internal fun MessageDeleteDialog(
    capability: MessageDeleteCapability,
    mine: Boolean,
    senderDisplayName: String,
    deleteInFlight: Boolean,
    onDeleteForEveryone: () -> Unit,
    onDeleteForMe: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    val supportingCopy = messageDeleteSupportingCopy(capability, mine)
    MessageDeleteConfirmationDialog(
        title =
            if (supportingCopy == MessageDeleteSupportingCopy.MODERATOR_REMOVAL) {
                stringResource(R.string.confirm_delete_member_message_title, senderDisplayName)
            } else {
                stringResource(R.string.delete_message_title)
            },
        message =
            when (supportingCopy) {
                MessageDeleteSupportingCopy.MODERATOR_REMOVAL ->
                    if (capability.canDeleteForMe) {
                        stringResource(R.string.delete_message_scope_choice)
                    } else {
                        stringResource(R.string.confirm_delete_member_message_message)
                    }
                MessageDeleteSupportingCopy.SCOPE_CHOICE ->
                    stringResource(R.string.delete_message_scope_choice)
                MessageDeleteSupportingCopy.LOCAL_ONLY ->
                    stringResource(R.string.delete_message_local_only)
            },
        deleteInFlight = deleteInFlight,
        onDeleteForEveryone = onDeleteForEveryone.takeIf { capability.canDeleteForEveryone },
        onDeleteForMe = onDeleteForMe.takeIf { capability.canDeleteForMe || !capability.canDeleteForEveryone },
        onDismissRequest = onDismissRequest,
    )
}

/** Describes the actual scopes in a bulk selection and blocks dismissal while a delete is submitted. */
@Composable
@Suppress("FunctionNaming")
internal fun BatchMessageDeleteDialog(
    selectedCount: Int,
    breakdown: BatchDeleteBreakdown,
    deleteInFlight: Boolean,
    onDeleteForEveryone: () -> Unit,
    onDeleteForMe: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    MessageDeleteConfirmationDialog(
        title = pluralStringResource(R.plurals.batch_delete_title, selectedCount, selectedCount),
        message =
            when {
                !breakdown.canOfferDeleteForEveryone ->
                    pluralStringResource(R.plurals.batch_delete_local_only, selectedCount, selectedCount)
                breakdown.hideLocally > 0 ->
                    stringResource(
                        R.string.batch_delete_mixed_scope,
                        breakdown.deleteForEveryone,
                        breakdown.hideLocally,
                    )
                else -> stringResource(R.string.batch_delete_scope_choice)
            },
        deleteInFlight = deleteInFlight,
        onDeleteForEveryone = onDeleteForEveryone.takeIf { breakdown.canOfferDeleteForEveryone },
        onDeleteForMe = onDeleteForMe,
        onDismissRequest = onDismissRequest,
        dismissEnabled = { !deleteInFlight },
    )
}

/** One scope uses the standard Cancel/confirm row. Two scopes stack without squeezing translated labels. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
private fun MessageDeleteConfirmationDialog(
    title: String,
    message: String,
    deleteInFlight: Boolean,
    onDeleteForEveryone: (() -> Unit)?,
    onDeleteForMe: (() -> Unit)?,
    onDismissRequest: () -> Unit,
    dismissEnabled: () -> Boolean = { true },
) {
    val stacked = onDeleteForEveryone != null && onDeleteForMe != null
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismissRequest,
        dismissEnabled = dismissEnabled,
        title = { Text(title, Modifier.semantics { heading() }) },
        text = { Text(message, Modifier.fadingVerticalScroll(rememberScrollState())) },
        dismissButton =
            if (stacked) {
                null
            } else {
                { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } }
            },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                onDeleteForEveryone?.let {
                    DeleteScopeButton(R.string.delete_for_everyone, deleteInFlight, it, showProgress = deleteInFlight)
                }
                onDeleteForMe?.let { DeleteScopeButton(R.string.delete_for_me, deleteInFlight, it) }
                if (stacked) {
                    TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
                }
            }
        },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun DeleteScopeButton(
    labelRes: Int,
    deleteInFlight: Boolean,
    onDelete: () -> Unit,
    showProgress: Boolean = false,
) {
    TextButton(
        onClick = onDelete,
        enabled = !deleteInFlight,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
    ) {
        if (showProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(16.dp),
                color = LocalContentColor.current,
                strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(stringResource(labelRes))
    }
}
