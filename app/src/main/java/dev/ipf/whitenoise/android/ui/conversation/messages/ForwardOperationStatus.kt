package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ForwardOperationPhase
import dev.ipf.whitenoise.android.state.ForwardOperationSnapshot
import dev.ipf.whitenoise.android.state.ForwardTargetProgress
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.forwardTargetMembersRevision
import dev.ipf.whitenoise.android.state.forwardTargets
import dev.ipf.whitenoise.android.state.forwardTargetsRevision
import dev.ipf.whitenoise.android.ui.common.rememberGroupTitleCopy
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.CheckCircle
import java.util.Locale

internal const val FORWARD_OPERATION_STATUS_TEST_TAG = "forward-operation-status"
internal const val FORWARD_TARGET_TITLE_FALLBACK_LENGTH = 12

/** Observes app-wide forwarding snapshots and resolves target titles for the status strip. */
@Composable
@Suppress("FunctionNaming")
internal fun ForwardOperationStatusHost(
    appState: WhiteNoiseAppState,
    modifier: Modifier = Modifier,
) {
    val snapshot by appState.forwarding.state.collectAsState()
    val current = snapshot ?: return
    val titleCopy = rememberGroupTitleCopy()
    val targetIds = current.targets.map(ForwardTargetProgress::groupIdHex)
    val targetRevision = appState.forwardTargetsRevision
    // Titles captured at acceptance stay authoritative: a cross-account
    // destination's chats are not in the active account's forward-target list,
    // and the strip must never resolve them through another account's caches.
    val recordedTitles = appState.forwarding.targetTitles
    val titles =
        remember(
            targetIds,
            targetRevision,
            recordedTitles,
            appState.forwardTargetMembersRevision,
            appState.profileRevisionForCompose,
            titleCopy,
        ) {
            val itemsById =
                appState.forwardTargets().associateBy { item ->
                    item.group.groupIdHex.lowercase(Locale.ROOT)
                }
            targetIds.associateWith { groupIdHex ->
                recordedTitles[groupIdHex.lowercase(Locale.ROOT)]
                    ?: itemsById[groupIdHex.lowercase(Locale.ROOT)]?.let { item ->
                        chatListItemDisplayTitle(item, appState, titleCopy)
                    }
                    ?: groupIdHex.take(FORWARD_TARGET_TITLE_FALLBACK_LENGTH)
            }
        }
    val destinationAccountName =
        appState.forwarding.destinationAccountRef
            ?.takeIf { it != appState.activeAccountRef }
            ?.let { accountRef -> appState.accounts.firstOrNull { it.label == accountRef } }
            ?.let { account -> appState.networkDisplayName(account.accountIdHex) }
    ForwardOperationStatus(
        snapshot = current,
        targetTitles = titles,
        destinationAccountName = destinationAccountName,
        onCancel = { appState.forwarding.cancel() },
        onRetry = { appState.forwarding.retry() },
        onDismiss = { appState.forwarding.dismiss() },
        modifier = modifier,
    )
}

/**
 * Compact, non-modal forwarding activity strip. Navigation remains usable while
 * the optional details sheet exposes the exact per-target transfer/send state.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ForwardOperationStatus(
    snapshot: ForwardOperationSnapshot,
    targetTitles: Map<String, String>,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    destinationAccountName: String? = null,
) {
    val count =
        if (snapshot.isActive && snapshot.targets.size > 1) {
            "${snapshot.completedTargets}/${snapshot.targets.size}"
        } else {
            null
        }
    BackgroundOperationStatus(
        summary =
            BackgroundOperationSummary(
                title = forwardOperationSummary(snapshot),
                testTag = FORWARD_OPERATION_STATUS_TEST_TAG,
                progress = forwardOperationProgress(snapshot).takeIf { snapshot.isActive },
                detail = destinationAccountName?.let { stringResource(R.string.share_sending_as_value, it) },
                count = count,
            ),
        actions =
            BackgroundOperationActions(
                cancel = onCancel.takeIf { snapshot.canCancel },
                retry = onRetry.takeIf { snapshot.canRetry },
                dismiss = onDismiss.takeUnless { snapshot.isActive },
            ),
        modifier = modifier,
        icon = { ForwardOperationStatusIcon(snapshot) },
        details = { ForwardProgressContent(snapshot, targetTitles, Modifier.fillMaxWidth()) },
    )
}

/** Renders the leading icon for the forwarding operation's current phase. */
@Composable
@Suppress("FunctionNaming")
private fun ForwardOperationStatusIcon(snapshot: ForwardOperationSnapshot) {
    when (snapshot.phase) {
        ForwardOperationPhase.Preparing,
        ForwardOperationPhase.Running,
        ForwardOperationPhase.Cancelling,
        ->
            Icon(
                painter = painterResource(R.drawable.ic_forward),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        ForwardOperationPhase.Completed ->
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        ForwardOperationPhase.PartialFailure,
        ForwardOperationPhase.Failed,
        ->
            Icon(
                painter = painterResource(R.drawable.ic_error),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.error,
            )
        ForwardOperationPhase.Cancelled ->
            Icon(
                painter = painterResource(R.drawable.ic_close),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
    }
}

/** Summarizes the forwarding phase for the strip headline and the forward details sheet. */
@Composable
internal fun forwardOperationSummary(snapshot: ForwardOperationSnapshot): String =
    when (snapshot.phase) {
        ForwardOperationPhase.Completed ->
            pluralStringResource(
                R.plurals.forward_completed_summary,
                snapshot.completedTargets,
                snapshot.completedTargets,
            )
        ForwardOperationPhase.PartialFailure ->
            pluralStringResource(
                R.plurals.forward_partial_summary,
                snapshot.targets.size,
                snapshot.completedTargets,
                snapshot.targets.size,
            )
        ForwardOperationPhase.Failed -> stringResource(R.string.forward_failed_summary)
        ForwardOperationPhase.Cancelled -> stringResource(R.string.forward_cancelled)
        ForwardOperationPhase.Cancelling -> stringResource(R.string.forward_cancelling)
        ForwardOperationPhase.Preparing,
        ForwardOperationPhase.Running,
        -> stringResource(R.string.forward_progress_title)
    }

/** A destination's [reason] for stopping, followed by how many of its messages were sent before it stopped. */
@Composable
internal fun forwardFailedAfterPartial(
    reason: String,
    progress: ForwardTargetProgress,
): String =
    pluralStringResource(
        R.plurals.forward_failed_after_partial,
        progress.totalMessages,
        reason,
        progress.sentMessages,
        progress.totalMessages,
    )

/** Computes bounded fractional progress across attachment preparation, uploads, and message sends. */
private fun forwardOperationProgress(snapshot: ForwardOperationSnapshot): Float {
    val completedWork =
        snapshot.preparedAttachments +
            snapshot.targets.sumOf { target -> target.uploadedAttachments + target.sentMessages }
    val totalWork =
        snapshot.totalAttachments +
            snapshot.targets.sumOf { target -> target.totalAttachments + target.totalMessages }
    return if (totalWork == 0) 0f else (completedWork.toFloat() / totalWork.toFloat()).coerceIn(0f, 1f)
}
