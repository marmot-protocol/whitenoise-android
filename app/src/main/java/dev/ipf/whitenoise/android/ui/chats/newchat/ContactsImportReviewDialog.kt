package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.ContactsImportCandidate
import dev.ipf.whitenoise.android.state.ContactsImportPlan
import dev.ipf.whitenoise.android.state.contactsImportAccountSummary
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private const val MAX_PREVIEW_CONTACTS = 40
private val DIALOG_BODY_MAX_HEIGHT = 340.dp

internal const val CONTACTS_IMPORT_DIALOG_TAG = "contacts_import.dialog"
internal const val CONTACTS_IMPORT_CONFIRM_TAG = "contacts_import.confirm"
internal const val CONTACTS_IMPORT_CANCEL_TAG = "contacts_import.cancel"
internal const val CONTACTS_IMPORT_RETRY_TAG = "contacts_import.retry"
internal const val CONTACTS_IMPORT_ACCOUNT_TAG = "contacts_import.account"
internal const val CONTACTS_IMPORT_SUMMARY_TAG = "contacts_import.summary"
internal const val CONTACTS_IMPORT_PRIVACY_TAG = "contacts_import.privacy_notice"

/** Presentation state for the contacts import review, progress, retry, and error dialogs (#5162). */
internal sealed interface ContactsImportDialogState {
    data object Loading : ContactsImportDialogState

    data class Review(
        val plan: ContactsImportPlan,
    ) : ContactsImportDialogState

    data class Importing(
        val accountLabel: String,
        val completedCount: Int,
        val totalCount: Int,
    ) : ContactsImportDialogState

    data class Partial(
        val accountLabel: String,
        val addedCount: Int,
        val remainingCandidates: List<ContactsImportCandidate>,
        val completedHexes: Set<String>,
        val errorDetail: String? = null,
    ) : ContactsImportDialogState

    data class Error(
        val messageRes: Int,
    ) : ContactsImportDialogState
}

/** Displays review, progress, partial-retry, or error state for a contacts file import (#5162). */
@Composable
@Suppress("FunctionNaming")
internal fun ContactsImportReviewDialog(
    state: ContactsImportDialogState,
    ownerKey: Any,
    onConfirmImport: () -> Unit,
    onRetryMissing: () -> Unit,
    onCancelOrDismiss: () -> Unit,
) {
    when (state) {
        ContactsImportDialogState.Loading -> ContactsImportLoadingDialog(ownerKey, onCancelOrDismiss)
        is ContactsImportDialogState.Review ->
            ContactsImportPlanDialog(
                plan = state.plan,
                ownerKey = ownerKey,
                onConfirm = onConfirmImport,
                onCancel = onCancelOrDismiss,
            )
        is ContactsImportDialogState.Importing ->
            ContactsImportProgressDialog(
                state = state,
                ownerKey = ownerKey,
                onCancel = onCancelOrDismiss,
            )
        is ContactsImportDialogState.Partial ->
            ContactsImportPartialDialog(
                state = state,
                ownerKey = ownerKey,
                onRetry = onRetryMissing,
                onDismiss = onCancelOrDismiss,
            )
        is ContactsImportDialogState.Error ->
            ContactsImportErrorDialog(
                messageRes = state.messageRes,
                ownerKey = ownerKey,
                onDismiss = onCancelOrDismiss,
            )
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportLoadingDialog(
    ownerKey: Any,
    onCancel: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        ownerKey = ownerKey,
        modifier = Modifier.testTag(CONTACTS_IMPORT_DIALOG_TAG),
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.contacts_import_loading_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    stringResource(R.string.contacts_import_loading_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag(CONTACTS_IMPORT_CANCEL_TAG)) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportPlanDialog(
    plan: ContactsImportPlan,
    ownerKey: Any,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        ownerKey = ownerKey,
        modifier = Modifier.testTag(CONTACTS_IMPORT_DIALOG_TAG),
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.contacts_import_review_title)) },
        text = { ContactsImportPlanBody(plan) },
        dismissButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag(CONTACTS_IMPORT_CANCEL_TAG)) {
                Text(stringResource(R.string.cancel))
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = plan.newFollows.isNotEmpty(),
                modifier = Modifier.testTag(CONTACTS_IMPORT_CONFIRM_TAG),
            ) {
                val count = plan.newFollows.size
                Text(pluralStringResource(R.plurals.contacts_import_confirm_follow, count, count))
            }
        },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportPlanBody(plan: ContactsImportPlan) {
    val accountLabel = contactsImportAccountSummary(plan.account.displayName, plan.account.shortNpub)
    val scrollState = rememberScrollState()
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(max = DIALOG_BODY_MAX_HEIGHT)
                .fadingVerticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Text(
            text = stringResource(R.string.contacts_import_account_label, accountLabel),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag(CONTACTS_IMPORT_ACCOUNT_TAG),
        )
        ContactsImportSummaryRow(plan.newFollows.size, plan.duplicateCount, plan.invalidCount)
        Text(
            text = stringResource(R.string.contacts_import_public_notice),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag(CONTACTS_IMPORT_PRIVACY_TAG),
        )
        if (plan.newFollows.isEmpty()) {
            Text(
                text = stringResource(R.string.contacts_import_nothing_to_add),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            ContactsImportCandidatePreviewList(plan.newFollows)
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportSummaryRow(
    newCount: Int,
    duplicateCount: Int,
    invalidCount: Int,
) {
    val stackVertically =
        LocalDensity.current.fontScale >= 1.35f ||
            MaterialTheme.typography.bodyMedium.fontSize >= 18.sp
    Surface(
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag(CONTACTS_IMPORT_SUMMARY_TAG),
    ) {
        if (stackVertically) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ContactsImportStackedMetric(stringResource(R.string.contacts_import_metric_new), newCount)
                ContactsImportStackedMetric(stringResource(R.string.contacts_import_metric_duplicates), duplicateCount)
                ContactsImportStackedMetric(stringResource(R.string.contacts_import_metric_invalid), invalidCount)
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ContactsImportMetric(stringResource(R.string.contacts_import_metric_new), newCount, Modifier.weight(1f))
                ContactsImportMetric(
                    stringResource(R.string.contacts_import_metric_duplicates),
                    duplicateCount,
                    Modifier.weight(1f),
                )
                ContactsImportMetric(
                    stringResource(R.string.contacts_import_metric_invalid),
                    invalidCount,
                    Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportStackedMetric(
    label: String,
    value: Int,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(end = 12.dp),
        )
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportMetric(
    label: String,
    value: Int,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text = value.toString(),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportCandidatePreviewList(candidates: List<ContactsImportCandidate>) {
    val shown = candidates.take(MAX_PREVIEW_CONTACTS)
    val overflow = (candidates.size - shown.size).coerceAtLeast(0)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppDivider()
        shown.forEach { candidate ->
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                candidate.informationalLabel?.let { label ->
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = IdentityFormatter.short(candidate.npub),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (overflow > 0) {
            Text(
                text = stringResource(R.string.contacts_import_more_contacts, overflow),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportProgressDialog(
    state: ContactsImportDialogState.Importing,
    ownerKey: Any,
    onCancel: () -> Unit,
) {
    val progress =
        if (state.totalCount > 0) {
            state.completedCount.toFloat() / state.totalCount.toFloat()
        } else {
            0f
        }
    WhiteNoiseAlertDialog(
        ownerKey = ownerKey,
        dismissEnabled = { false },
        modifier = Modifier.testTag(CONTACTS_IMPORT_DIALOG_TAG),
        onDismissRequest = {},
        title = { Text(stringResource(R.string.contacts_import_in_progress_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                Text(
                    text = stringResource(R.string.contacts_import_account_label, state.accountLabel),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag(CONTACTS_IMPORT_ACCOUNT_TAG),
                )
                LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text(
                    text =
                        stringResource(
                            R.string.contacts_import_progress_status,
                            state.completedCount,
                            state.totalCount,
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onCancel, modifier = Modifier.testTag(CONTACTS_IMPORT_CANCEL_TAG)) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportPartialDialog(
    state: ContactsImportDialogState.Partial,
    ownerKey: Any,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val remainingCount = state.remainingCandidates.size
    WhiteNoiseAlertDialog(
        ownerKey = ownerKey,
        modifier = Modifier.testTag(CONTACTS_IMPORT_DIALOG_TAG),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.contacts_import_partial_title)) },
        text = {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = DIALOG_BODY_MAX_HEIGHT)
                        .fadingVerticalScroll(),
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                Text(
                    text = stringResource(R.string.contacts_import_account_label, state.accountLabel),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag(CONTACTS_IMPORT_ACCOUNT_TAG),
                )
                Text(
                    text =
                        stringResource(
                            R.string.contacts_import_partial_summary,
                            state.addedCount,
                            remainingCount,
                        ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                state.errorDetail?.takeIf(String::isNotBlank)?.let { detail ->
                    Text(
                        text = detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(CONTACTS_IMPORT_CANCEL_TAG)) {
                Text(stringResource(R.string.done))
            }
        },
        confirmButton = {
            TextButton(onClick = onRetry, modifier = Modifier.testTag(CONTACTS_IMPORT_RETRY_TAG)) {
                Text(stringResource(R.string.contacts_import_retry_missing, remainingCount))
            }
        },
    )
}

@Composable
@Suppress("FunctionNaming")
private fun ContactsImportErrorDialog(
    messageRes: Int,
    ownerKey: Any,
    onDismiss: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        ownerKey = ownerKey,
        modifier = Modifier.testTag(CONTACTS_IMPORT_DIALOG_TAG),
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.contacts_import_error_title)) },
        text = { Text(stringResource(messageRes)) },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag(CONTACTS_IMPORT_CANCEL_TAG)) {
                Text(stringResource(R.string.ok))
            }
        },
    )
}
