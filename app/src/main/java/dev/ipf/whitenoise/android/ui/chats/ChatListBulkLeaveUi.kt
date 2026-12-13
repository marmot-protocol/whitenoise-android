package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.BulkLeaveBlockReason
import dev.ipf.whitenoise.android.state.ChatDepartureStage
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/** Shared progress and result view for chat-departure and keep-history bulk-leave batches. */
@Composable
@Suppress("FunctionNaming")
internal fun ChatDepartureProgressView(
    request: PendingChatDeparture,
    ui: ChatDepartureUi,
    actionLabel: String,
    onDismiss: () -> Unit,
    onRetry: (List<ChatDepartureTarget>) -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("chat.departure.progress"),
        title = { Text(actionLabel) },
        text = {
            val result = ui.result
            when {
                result == null -> Text(ui.progress)
                request.keepHistory -> BulkLeaveResultContent(result, request.allReportedTargets, ui.stages)
                else -> ChatDepartureResultContent(result, request.targets, ui.stages, abandon = request.abandon)
            }
        },
        icon = if (ui.busy) ({ CircularProgressIndicator() }) else null,
        confirmButton = {
            ui.result?.takeIf { it.outstanding.isNotEmpty() }?.let { result ->
                TextButton(onClick = { onRetry(request.targets.filter { it.groupId in result.outstanding }) }) {
                    Text(stringResource(R.string.retry))
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
    )
}

/** Notes any selected groups excluded at review time (such as sole-member or already-leaving groups). */
@Composable
@Suppress("FunctionNaming")
internal fun BulkLeaveReviewSkippedNote(request: PendingChatDeparture) {
    if (request.preExcludedTargets.isEmpty()) return
    Column(
        modifier = Modifier.padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.chat_bulk_leave_review_skipped_header),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        request.preExcludedTargets.forEach { target ->
            val outcome = request.preResolvedOutcomes[target.groupId]
            val detail =
                bulkLeaveOutcomeDetail(
                    outcome = outcome,
                    reason = request.preResolvedReasons[target.groupId],
                    stage = null,
                )
            EmojiLabel(target.title, suffix = ": ${stringResource(detail)}")
        }
    }
}

/** Reports completed, pending, blocked, and unfinished groups individually after a keep-history leave batch. */
@Composable
@Suppress("FunctionNaming")
internal fun BulkLeaveResultContent(
    result: ChatDepartureBatchResult,
    targets: List<ChatDepartureTarget>,
    stages: Map<String, ChatDepartureStage>,
) {
    val summary =
        if (result.outstanding.isEmpty()) {
            stringResource(
                R.string.chat_bulk_leave_result_summary,
                result.completed,
                result.pending,
                result.blocked,
            )
        } else {
            stringResource(
                R.string.chat_bulk_leave_result_summary_with_unfinished,
                result.completed,
                result.pending,
                result.blocked,
                result.outstanding.size,
            )
        }
    Column(
        modifier = Modifier.fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(summary)
        targets.forEach { target ->
            val detail =
                bulkLeaveOutcomeDetail(
                    outcome = result.outcomes[target.groupId],
                    reason = result.blockReasons[target.groupId],
                    stage = stages[target.groupId],
                )
            EmojiLabel(target.title, suffix = ": ${stringResource(detail)}")
        }
    }
}

@StringRes
internal fun bulkLeaveOutcomeDetail(
    outcome: ChatDepartureOutcome?,
    reason: BulkLeaveBlockReason?,
    stage: ChatDepartureStage?,
): Int =
    when (outcome) {
        ChatDepartureOutcome.COMPLETED -> R.string.chat_bulk_leave_outcome_completed
        ChatDepartureOutcome.PENDING -> R.string.chat_bulk_leave_outcome_pending
        ChatDepartureOutcome.BLOCKED, ChatDepartureOutcome.SKIPPED -> bulkLeaveBlockReasonLabel(reason)
        ChatDepartureOutcome.FAILED, ChatDepartureOutcome.NOT_STARTED, null ->
            when (stage) {
                ChatDepartureStage.ADMIN_GRANTED -> R.string.chat_departure_admin_granted
                ChatDepartureStage.ADMIN_DEMOTED -> R.string.toast_demoted_but_couldnt_leave
                else -> R.string.toast_leave_not_confirmed_history_kept
            }
    }

@StringRes
internal fun bulkLeaveBlockReasonLabel(reason: BulkLeaveBlockReason?): Int =
    when (reason) {
        BulkLeaveBlockReason.SOLE_MEMBER -> R.string.chat_bulk_leave_reason_sole_member
        BulkLeaveBlockReason.SOLE_ADMIN -> R.string.toast_make_another_admin_before_leaving
        BulkLeaveBlockReason.LEAVE_BLOCKED_LAST_ADMIN -> R.string.chat_bulk_leave_reason_leave_blocked_last_admin
        BulkLeaveBlockReason.ALREADY_LEFT -> R.string.chat_bulk_leave_reason_already_left
        BulkLeaveBlockReason.PENDING_INVITE -> R.string.chat_bulk_leave_reason_pending_invite
        BulkLeaveBlockReason.SUCCESSOR_SKIPPED -> R.string.chat_bulk_leave_reason_successor_skipped
        null -> R.string.toast_couldnt_leave_chat
    }
