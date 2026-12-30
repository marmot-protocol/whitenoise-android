@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.ReInitSuccessorStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.dismissMissingSuccessor
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.conversation.LocalSettingsLayerActive

/**
 * The same read-only composer gate covers an ended group and an upgrade awaiting a new group. Stopping the wait runs
 * app-wide; its failure is reported only while this notice is still in view.
 */
@Composable
internal fun TerminalGroupComposerNotice(controller: ConversationController) {
    val group = controller.group
    if (!group.reinitialized) {
        DisbandedGroupComposerNotice(disbanded = group.disbanded)
        return
    }
    var busy by remember(controller, group.groupIdHex) { mutableStateOf(false) }
    val inView by rememberUpdatedState(LocalSettingsLayerActive.current)
    val composed = remember(controller, group.groupIdHex) { booleanArrayOf(true) }
    DisposableEffect(composed) {
        composed[0] = true
        onDispose { composed[0] = false }
    }
    UpgradeComposerNotice(group.successorStatus, busy) {
        if (!busy) {
            busy = true
            controller.appState.launchMutation {
                try {
                    controller.dismissMissingSuccessor(group, reportsFailure = { composed[0] && inView })
                } finally {
                    busy = false
                }
            }
        }
    }
}

/** Only a missing upgrade can be dismissed. Cancelling leaves the pending invitation intact. */
@Composable
internal fun UpgradeComposerNotice(
    status: ReInitSuccessorStatusFfi?,
    busy: Boolean,
    onConfirm: () -> Unit,
) {
    var confirming by remember(status) { mutableStateOf(false) }
    val message =
        when (status) {
            ReInitSuccessorStatusFfi.AWAITING -> R.string.group_upgrade_pending
            ReInitSuccessorStatusFfi.NOT_RECEIVED -> R.string.group_upgrade_missing
            ReInitSuccessorStatusFfi.DISMISSED -> R.string.group_upgrade_dismissed_notice
            null -> R.string.group_upgrade_history
        }
    val action: (@Composable ColumnScope.() -> Unit)? =
        if (status == ReInitSuccessorStatusFfi.NOT_RECEIVED) {
            {
                TextButton(onClick = { confirming = true }, enabled = !busy) {
                    Text(stringResource(R.string.group_upgrade_stop_waiting))
                }
            }
        } else {
            null
        }
    ComposerNotice(
        text = stringResource(message),
        title =
            stringResource(R.string.group_upgrade_missing_title)
                .takeIf { status == ReInitSuccessorStatusFfi.NOT_RECEIVED },
        modifier = Modifier.testTag("conversation.upgrade_notice"),
        action = action,
    )
    if (confirming) {
        ConfirmDialog(
            title = stringResource(R.string.group_upgrade_dismiss_title),
            message = stringResource(R.string.group_upgrade_dismiss_message),
            confirmLabel = stringResource(R.string.group_upgrade_stop_waiting),
            destructive = true,
            onConfirm = {
                confirming = false
                onConfirm()
            },
            onDismiss = { confirming = false },
        )
    }
}
