@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.DiagnosticsExporterStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.diagnosticsInvitation
import dev.ipf.whitenoise.android.state.retryUsageDiagnostics
import dev.ipf.whitenoise.android.state.setTelemetryEnabled
import dev.ipf.whitenoise.android.ui.common.AnimatedBasicAlertDialog
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogSurface
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Full settings disclosure as settings explainers; onboarding offers the same information in each choice's
 * Details section.
 */
@Composable
internal fun UsageDiagnosticsDisclosure() {
    Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        listOf(
            R.string.usage_diagnostics_disclosure,
            R.string.diagnostics_group_disclosure,
            R.string.diagnostics_existing_logs,
            R.string.diagnostics_retention,
            R.string.diagnostics_disable_disclosure,
        ).forEach { text ->
            SettingsExplainer(stringResource(text))
        }
    }
}

/** Maps MDK's independent exporter decisions to truthful user-facing status. */
internal fun diagnosticsStatusLabel(status: DiagnosticsExporterStatusFfi?): Int =
    when (status) {
        DiagnosticsExporterStatusFfi.DISABLED -> R.string.usage_diagnostics_off
        DiagnosticsExporterStatusFfi.CONSENT_REQUIRED -> R.string.usage_diagnostics_permission_needed
        DiagnosticsExporterStatusFfi.UNCONFIGURED -> R.string.usage_diagnostics_unconfigured
        DiagnosticsExporterStatusFfi.UNSUPPORTED_BUILD -> R.string.usage_diagnostics_unsupported
        DiagnosticsExporterStatusFfi.READY -> R.string.usage_diagnostics_ready
        DiagnosticsExporterStatusFfi.CONFIGURATION_REJECTED -> R.string.usage_diagnostics_rejected
        null -> R.string.usage_diagnostics_unknown
    }

/** Presents the pending choice immediately while the native receipt remains the collection authority. */
@Composable
private fun UsageDiagnosticsChoice(
    appState: WhiteNoiseAppState,
    enabled: Boolean,
    onChoiceStarted: () -> Unit,
) {
    val state = appState.diagnostics
    ConsentSwitchRow(
        title = stringResource(R.string.onboarding_share_usage_title),
        subtitle = stringResource(R.string.onboarding_share_usage_summary),
        explanation = stringResource(R.string.explanation_diagnostics_usage),
        checked = state.selected,
        enabled = enabled && state.snapshot != null && !state.failed,
        saving = state.busy,
        onCheckedChange = { enabled ->
            onChoiceStarted()
            appState.launchMutation { appState.setTelemetryEnabled(enabled) }
        },
    )
}

/** Keeps loading and failed-save recovery visible without replacing or moving either choice. */
@Composable
private fun UsageDiagnosticsFeedback(appState: WhiteNoiseAppState) {
    val state = appState.diagnostics
    if (state.snapshot == null && !state.failed) {
        Text(stringResource(R.string.usage_diagnostics_loading), style = MaterialTheme.typography.bodySmall)
    }
    if (state.failed) {
        UsageDiagnosticsFailure(
            busy = state.busy,
            retry = { appState.launchMutation { appState.retryUsageDiagnostics() } },
        )
    }
}

/**
 * The prototype's consent sheet: a title with a close glyph, the choices, then the
 * disclosure. It carries no confirm button, so closing the sheet — by the glyph, a drag,
 * the scrim or back — is what records the receipt, and the sheet refuses to close while a
 * choice is still being written so no dismissal can lose one.
 *
 * Once a close has failed and no retry is running, the sheet can be dismissed again without
 * writing anything: [onDismissFailedClose] leaves the decline unsaved, so MDK keeps collection
 * off and the next launch asks again rather than trapping the reader behind a failing store.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun UsageDiagnosticsPrompt(
    appState: WhiteNoiseAppState,
    onChoiceStarted: () -> Unit = {},
    onCloseStarted: () -> Unit,
    closeFailed: Boolean = false,
    closeBusy: Boolean = false,
    onRetryClose: () -> Unit = {},
    onDismissFailedClose: () -> Unit = {},
    onDone: () -> Unit,
) {
    var loggingBusy by remember { mutableStateOf(false) }
    val close = remember { PromptCloseState() }
    val closeBusyNow by rememberUpdatedState(closeBusy)
    val closeFailedNow by rememberUpdatedState(closeFailed)

    /** Reads live state so a close in the same frame as a choice's save still sees that save. */
    fun currentCloseMode() =
        promptCloseMode(
            idle = !appState.diagnostics.busy && !loggingBusy && !closeBusyNow,
            receiptSettled = !appState.diagnostics.failed && appState.diagnostics.snapshot != null,
            closeFailed = closeFailedNow,
        )
    val closeMode = currentCloseMode()
    // `rememberModalBottomSheetState` keys its saved state on `confirmValueChange`, so a lambda that
    // captures `settled` gets a new identity the moment a choice starts writing — and the sheet state
    // is rebuilt underneath it, which the reader sees as the sheet closing and reopening on every tap.
    // The lambda is remembered once and reads the current value through a snapshot instead.
    val settledNow by rememberUpdatedState(closeMode != null || close.closing)
    val confirmValueChange = remember { { value: SheetValue -> value != SheetValue.Hidden || settledNow } }
    val sheetState =
        rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = confirmValueChange,
        )
    val finish =
        rememberPromptFinish(
            close,
            hide = sheetState::hide,
            mode = ::currentCloseMode,
            onCloseStarted = onCloseStarted,
            onDone = onDone,
            onDismissFailedClose = onDismissFailedClose,
        )
    WhiteNoiseModalBottomSheet(
        onDismissRequest = finish,
        sheetState = sheetState,
    ) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section)) {
            WhiteNoiseSheetHeader(
                title = stringResource(R.string.usage_diagnostics_prompt_title),
                onClose = finish,
                closeEnabled = closeMode != null,
            )
            DiagnosticsCloseFailure(closeFailed, closeBusy, onRetryClose)
            UsageDiagnosticsPromptBody(
                appState,
                loggingBusy,
                onChoiceStarted,
                showFeedback = !closeFailed,
                choicesEnabled = !closeBusy && !close.closing && !closeFailed,
            ) { loggingBusy = it }
        }
    }
}

/** Shows the save error with a retry action, disabled while a save is [busy]. */
@Composable
private fun DiagnosticsCloseFailure(
    failed: Boolean,
    busy: Boolean,
    retry: () -> Unit,
) {
    if (failed) {
        Box(Modifier.padding(horizontal = WhiteNoiseSheetInset)) {
            UsageDiagnosticsFailure(busy = busy, retry = retry)
        }
    }
}

/** Short choices with independently expandable disclosures, followed by loading/save feedback. */
@Composable
private fun ColumnScope.UsageDiagnosticsPromptBody(
    appState: WhiteNoiseAppState,
    loggingBusy: Boolean,
    onChoiceStarted: () -> Unit,
    showFeedback: Boolean = true,
    choicesEnabled: Boolean = true,
    onLoggingBusyChange: (Boolean) -> Unit,
) {
    Column(
        Modifier
            .weight(1f, fill = false)
            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
            .padding(bottom = WhiteNoiseSpacing.Section)
            .fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.ConversationCluster),
    ) {
        Text(
            stringResource(R.string.diagnostics_prompt_intro),
            modifier = Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Column {
                DiagnosticsChoiceDetails(
                    title = stringResource(R.string.onboarding_share_usage_title),
                    tag = "diagnostics.usage.details",
                    details =
                        listOf(
                            R.string.usage_diagnostics_disclosure,
                            R.string.diagnostics_retention,
                            R.string.diagnostics_disable_disclosure,
                        ),
                ) { UsageDiagnosticsChoice(appState, choicesEnabled, onChoiceStarted) }
                AppDivider(
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                DiagnosticsChoiceDetails(
                    title = stringResource(R.string.onboarding_share_logs_title),
                    tag = "diagnostics.logs.details",
                    details =
                        listOf(
                            R.string.audit_upload_subtitle,
                            R.string.diagnostics_group_disclosure,
                            R.string.diagnostics_existing_logs,
                            R.string.diagnostics_retention,
                            R.string.diagnostics_disable_disclosure,
                        ),
                ) {
                    IndependentAuditLogChoice(
                        appState,
                        loggingBusy,
                        onChoiceStarted,
                        onLoggingBusyChange,
                        choicesEnabled,
                    )
                }
            }
        }
        UsageDiagnosticsPromptNotes(appState, showFeedback)
    }
}

/** Renewal and unshared-log notes below the choices, then loading/save feedback. */
@Composable
private fun UsageDiagnosticsPromptNotes(
    appState: WhiteNoiseAppState,
    showFeedback: Boolean,
) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (appState.auditUploadConsentRequired) {
            Text(stringResource(R.string.audit_upload_renew), style = MaterialTheme.typography.bodySmall)
        }
        if (appState.diagnosticsInvitation.recording) {
            Text(stringResource(R.string.diagnostics_unshared_logs_note), style = MaterialTheme.typography.bodySmall)
        }
        if (showFeedback) UsageDiagnosticsFeedback(appState)
    }
}

/** Saves technical logging independently of the usage receipt and reports failures in place. */
@Composable
private fun IndependentAuditLogChoice(
    appState: WhiteNoiseAppState,
    busy: Boolean,
    onChoiceStarted: () -> Unit,
    onBusyChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    var failed by remember { mutableStateOf(false) }
    var pendingChoice by remember { mutableStateOf<Boolean?>(null) }

    fun saveChoice(enabled: Boolean) {
        pendingChoice = enabled
        onBusyChange(true)
        appState.launchMutation {
            try {
                failed = !appState.setAuditLogsEnabled(enabled)
            } finally {
                pendingChoice = null
                onBusyChange(false)
            }
        }
    }
    ConsentSwitchRow(
        title = stringResource(R.string.onboarding_share_logs_title),
        subtitle = stringResource(R.string.onboarding_share_logs_summary),
        explanation = stringResource(R.string.explanation_diagnostics_logs),
        checked = pendingChoice ?: (appState.auditLogSettings?.enabled == true),
        enabled = enabled && appState.auditLogSettings != null,
        saving = busy,
        onCheckedChange = { enabled ->
            onChoiceStarted()
            saveChoice(enabled)
        },
    )
    if (failed) {
        WhiteNoiseCallout(
            text = stringResource(R.string.usage_diagnostics_error),
            icon = R.drawable.ic_error,
            isError = true,
        )
    }
}

/** The failed usage-diagnostics read or save, with the Retry that re-runs it. */
@Suppress("FunctionNaming")
@Composable
internal fun UsageDiagnosticsFailure(
    busy: Boolean,
    retry: () -> Unit,
) {
    WhiteNoiseCallout(
        text = stringResource(R.string.usage_diagnostics_error),
        icon = R.drawable.ic_error,
        isError = true,
    ) {
        TextButton(enabled = !busy, onClick = retry, modifier = Modifier.align(Alignment.End)) {
            Text(stringResource(R.string.retry))
        }
    }
}

/** Prominent disclosure shown before enabling audit uploads from Diagnostics & Improvements settings. */
@Composable
internal fun AuditUploadConsentDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    ownerKey: Any? = Unit,
) {
    AnimatedBasicAlertDialog(onDismissRequest = onDismiss, ownerKey = ownerKey) {
        WhiteNoiseDialogSurface {
            AuditUploadConsentContent(dismiss, { close(onConfirm) })
        }
    }
}

/** Scrolls the sensitive-data explanation while keeping both decisions reachable. */
@Composable
internal fun AuditUploadConsentContent(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Column(
        Modifier.widthIn(max = 360.dp).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.audit_upload_confirm_title), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.audit_upload_disclosure),
            modifier =
                Modifier
                    .weight(1f, fill = false)
                    .testTag("audit.consent.disclosure")
                    .fadingVerticalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodyMedium,
        )
        TextButton(modifier = Modifier.fillMaxWidth(), onClick = onConfirm) {
            Text(stringResource(R.string.audit_upload_confirm))
        }
        TextButton(modifier = Modifier.fillMaxWidth(), onClick = onDismiss) {
            Text(stringResource(R.string.cancel))
        }
    }
}
