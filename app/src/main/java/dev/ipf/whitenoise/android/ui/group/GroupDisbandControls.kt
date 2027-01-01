@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import android.icu.text.ListFormatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.DisbandFailureReasonFfi
import dev.ipf.marmotkit.DisbandRequestFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.acknowledgeDisbandFailure
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Non-destructive opt-in row that installs the disbanding capability on the group. */
internal fun SettingsGroupScope.groupDisbandEnableRow(
    management: GroupManagementStateFfi?,
    enabled: Boolean,
    enableInProgress: Boolean,
    onEnable: () -> Unit,
) {
    management ?: return
    if (management.disbandRequest is DisbandRequestFfi.Pending) return
    if (management.canEnableDisbanding && !management.disbandingEnabled) {
        row("enable_disbanding") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.group_disband_enable_action),
                explanation = stringResource(R.string.explanation_group_enable_disbanding),
                onClick = onEnable,
                enabled = enabled,
                leading = { DisbandLeading(inProgress = enableInProgress) },
            )
        }
    }
}

/** Destructive row that permanently disbands the group for every member after confirmation. */
internal fun SettingsGroupScope.groupDisbandDangerRow(
    management: GroupManagementStateFfi?,
    enabled: Boolean,
    disbandInProgress: Boolean,
    onDisbandRequested: () -> Unit,
) {
    management ?: return
    if (management.disbandRequest is DisbandRequestFfi.Pending) return
    if (management.disbandingEnabled && management.canDisband) {
        row("disband") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.group_disband_action),
                explanation = stringResource(R.string.explanation_group_disband),
                onClick = onDisbandRequested,
                enabled = enabled,
                destructive = true,
                leading = { DisbandLeading(inProgress = disbandInProgress) },
            )
        }
    }
}

/** Connects the status to the current role and the viewing account's cached names. */
@Composable
internal fun GroupDisbandOverviewStatus(
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    actions: GroupDetailsActions,
) {
    GroupDisbandStatus(
        management = controller.managementState,
        isCurrentAdmin = controller.isSelfAdmin,
        displayName = { accountId ->
            appState.contactNicknameFor(controller.boundAccountRef, accountId)
                ?: appState.accountDisplayNameCached(accountId)
        },
        requestProfiles = appState::requestProfiles,
    ) {
        actions.runMutation(
            action = GroupMutationAction.Disband,
            mutation = { controller.acknowledgeDisbandFailure() },
        )
    }
}

/** Convergence progress, a failed request with its dismiss, and the engine's blockers under the rows. */
@Composable
internal fun GroupDisbandStatus(
    management: GroupManagementStateFfi?,
    isCurrentAdmin: Boolean,
    displayName: (String) -> String,
    requestProfiles: (Iterable<String>) -> Unit,
    onAcknowledgeFailure: () -> Unit,
) {
    management ?: return
    when (val request = management.disbandRequest) {
        is DisbandRequestFfi.Pending -> {
            DisbandCaptionText(stringResource(R.string.group_disband_pending))
            return
        }
        is DisbandRequestFfi.Failed -> DisbandFailureRows(reason = request.reason, onDismiss = onAcknowledgeFailure)
        else -> Unit
    }
    GroupDisbandBlockerCaptions(management, isCurrentAdmin, displayName, requestProfiles)
}

/** Explains the viewer's own blocker and resolves other accounts only for admins. */
@Composable
private fun GroupDisbandBlockerCaptions(
    management: GroupManagementStateFfi,
    isCurrentAdmin: Boolean,
    displayName: (String) -> String,
    requestProfiles: (Iterable<String>) -> Unit,
) {
    if (management.ownAccountBlocksDisbanding) {
        DisbandCaptionText(stringResource(R.string.group_disband_own_blocker))
    }
    if (!isCurrentAdmin || !management.isSelfAdmin) return
    val otherBlockers =
        management.disbandingBlockers.filterNot { blocker ->
            blocker.equals(management.myAccountIdHex, ignoreCase = true)
        }
    if (otherBlockers.isNotEmpty()) {
        LaunchedEffect(management.myAccountIdHex, otherBlockers) {
            requestProfiles(otherBlockers)
        }
        val locale = LocalConfiguration.current.locales[0]
        val names = ListFormatter.getInstance(locale).format(otherBlockers.map(displayName))
        DisbandCaptionText(stringResource(R.string.group_disband_member_blockers, names))
    }
}

/** The terminal confirmation before the engine ends the group for everyone. */
@Composable
internal fun GroupDisbandConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    identity: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    ownerKey: Any? = Unit,
) {
    ConfirmDialog(
        ownerKey = ownerKey,
        title = stringResource(R.string.group_disband_dialog_title),
        message = stringResource(R.string.group_disband_dialog_message),
        confirmLabel = stringResource(R.string.group_disband_confirm),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        destructive = true,
        identity = identity,
        confirmEnabled = enabled,
    )
}

/** Leading glyph of a disband row: progress while in flight, else the delete glyph. */
@Composable
private fun DisbandLeading(inProgress: Boolean) {
    if (inProgress) {
        CircularProgressIndicator(modifier = Modifier.size(DisbandProgressSize), strokeWidth = 2.dp)
    } else {
        SettingsLeadingIcon(R.drawable.ic_delete)
    }
}

private val DisbandProgressSize = 18.dp

/** A muted, full-width caption line under the disband controls: a pending request, or who still blocks disbanding. */
@Composable
private fun DisbandCaptionText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = 8.dp),
    )
}

/** The sentence that explains why MarmotKit stopped a disband, one for each failure reason. */
@StringRes
internal fun disbandFailureReasonText(reason: DisbandFailureReasonFfi): Int =
    when (reason) {
        DisbandFailureReasonFfi.NO_LONGER_ADMIN -> R.string.group_change_reason_not_admin
        DisbandFailureReasonFfi.NO_LONGER_MEMBER -> R.string.group_change_reason_not_member
    }

/** The failed disband with its localized reason, and the button that acknowledges it. */
@Composable
private fun DisbandFailureRows(
    reason: DisbandFailureReasonFfi,
    onDismiss: () -> Unit,
) {
    Text(
        "${stringResource(R.string.group_disband_failed)} · ${stringResource(disbandFailureReasonText(reason))}",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = 4.dp),
    )
    TextButton(
        onClick = onDismiss,
        modifier = Modifier.padding(horizontal = Dimens.spaceLg),
    ) {
        Text(stringResource(R.string.dismiss))
    }
}
