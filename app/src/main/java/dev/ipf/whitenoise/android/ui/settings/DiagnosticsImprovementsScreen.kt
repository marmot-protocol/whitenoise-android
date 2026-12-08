package dev.ipf.whitenoise.android.ui.settings

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AUDIT_LOG_JSONL_MIME_TYPE
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.auditLogExportMimeType
import dev.ipf.whitenoise.android.state.auditLogShareChooserIntent
import dev.ipf.whitenoise.android.state.deleteAuditLogs
import dev.ipf.whitenoise.android.state.prepareAuditLogArchiveForExport
import dev.ipf.whitenoise.android.state.retryUsageDiagnostics
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.setTelemetryEnabled
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch
import java.io.File

/**
 * Diagnostics & Improvements: the native usage receipt and the independent audit-log choice as two switches, the
 * disclosure and exporter status beneath them, and the stored audit files' export and delete actions (D14, M098).
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun DiagnosticsImprovementsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val auditDiagnostics = rememberAuditDiagnosticsSettings(appState)
    val clearLogsDescription =
        listOf(
            stringResource(R.string.delete_audit_logs),
            stringResource(R.string.diagnostics_storage_device),
            stringResource(R.string.delete_audit_logs_subtitle),
        ).joinToString(". ")
    val state = appState.diagnostics
    var auditLogsBusy by remember { mutableStateOf(false) }
    var confirmAuditUpload by remember { mutableStateOf(false) }
    var exportConfirmOpen by rememberSaveable { mutableStateOf(false) }
    var auditPickerOpen by rememberSaveable { mutableStateOf(false) }
    var deleteConfirmOpen by rememberSaveable { mutableStateOf(false) }
    val export = appState.auditLogExport
    LaunchedEffect(appState.runtimeGeneration) { appState.refreshSecurityPrivacySettings() }

    /** Runs an audit-log mutation with the busy flag. */
    fun runAuditMutation(block: suspend () -> Unit) {
        auditLogsBusy = true
        appState.launchMutation {
            try {
                block()
            } finally {
                auditLogsBusy = false
            }
        }
    }

    if (confirmAuditUpload) {
        AuditUploadConsentDialog(
            ownerKey = Triple(appState, appState.activeAccountRef, appState.runtimeGeneration),
            onDismiss = { confirmAuditUpload = false },
            onConfirm = {
                confirmAuditUpload = false
                runAuditMutation {
                    appState.setAuditLogsEnabled(true)
                    auditDiagnostics.refreshDelivery()
                }
            },
        )
    }
    SettingsScaffold(title = stringResource(R.string.diagnostics_improvements), onBack = onBack) {
        SettingsList {
            item(key = "search.DiagnosticsImprovements.1") {
                SettingsGroup(
                    modifier = Modifier.testTag("diagnostics.choices.group"),
                    destination = SettingsDetail.DiagnosticsImprovements,
                    surface = "diagnostics-choices",
                ) {
                    row("usage") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.usage_diagnostics_title),
                            checked = state.selected,
                            onCheckedChange = { enabled ->
                                appState.launchMutation { appState.setTelemetryEnabled(enabled) }
                            },
                            subtitle = stringResource(R.string.usage_diagnostics_subtitle),
                            explanation = stringResource(R.string.explanation_diagnostics_usage),
                            enabled = state.snapshot != null && !state.failed,
                            busy = state.busy,
                            leading = { SettingsLeadingIcon(R.drawable.ic_analytics) },
                        )
                    }
                    row("audit_logs") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.audit_upload_title),
                            checked = appState.auditLogSettings?.enabled == true,
                            onCheckedChange = { enabled ->
                                // Enabling uploads needs the prominent disclosure first; turning them off does not.
                                if (enabled) {
                                    confirmAuditUpload = true
                                } else {
                                    runAuditMutation {
                                        appState.setAuditLogsEnabled(false)
                                        auditDiagnostics.refreshDelivery()
                                    }
                                }
                            },
                            subtitle = stringResource(R.string.audit_upload_subtitle),
                            explanation = stringResource(R.string.explanation_diagnostics_logs),
                            enabled = appState.auditLogSettings != null && !auditLogsBusy,
                            busy = auditLogsBusy,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                        )
                    }
                }
            }
            item(key = "search.DiagnosticsImprovements.2") { DiagnosticsDisclosure(appState) }
            item(key = "search.DiagnosticsImprovements.delivery") {
                AuditDeliverySection(
                    settings = auditDiagnostics,
                    consentBusy = auditLogsBusy,
                    onRefresh = { scope.launch { auditDiagnostics.refreshDelivery() } },
                    onResume = { scope.launch { auditDiagnostics.resumeDelivery() } },
                )
            }
            item(key = "search.DiagnosticsImprovements.3") {
                SettingsSection(stringResource(R.string.stored_audit_logs))
            }
            item(key = "search.DiagnosticsImprovements.4") {
                SettingsGroup(modifier = Modifier.testTag("diagnostics.stored.group")) {
                    row("audit_retention") { rowContext ->
                        AuditRetentionRow(
                            context = rowContext,
                            settings = auditDiagnostics,
                            onRefresh = { scope.launch { auditDiagnostics.refreshRetention() } },
                            onChoose = { days, confirmed ->
                                scope.launch { auditDiagnostics.chooseRetention(days, confirmed) }
                            },
                        )
                    }
                    row("select_audit_files") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.choose_audit_files),
                            modifier = Modifier.testTag("audit.files.open"),
                            subtitle = stringResource(R.string.choose_audit_files_subtitle),
                            onClick = { auditPickerOpen = true },
                            enabled = !auditLogsBusy && !export.inFlight,
                            explanation = stringResource(R.string.explanation_privacy_audit_choose),
                            leading = { SettingsLeadingIcon(R.drawable.ic_file_open) },
                        )
                    }
                    row("export") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.export_audit_logs),
                            onClick = { if (!export.inFlight) exportConfirmOpen = true },
                            subtitle = stringResource(R.string.export_audit_logs_subtitle),
                            enabled = !auditLogsBusy && !export.inFlight,
                            explanation = stringResource(R.string.explanation_privacy_audit_export),
                            leading = { SettingsLeadingIcon(R.drawable.ic_upload_file) },
                        )
                    }
                    row("delete") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.delete_audit_logs),
                            modifier = Modifier.semantics { contentDescription = clearLogsDescription },
                            onClick = { deleteConfirmOpen = true },
                            subtitle = stringResource(R.string.diagnostics_storage_device),
                            enabled = !auditLogsBusy && !export.inFlight,
                            destructive = true,
                            explanation = stringResource(R.string.explanation_privacy_audit_clear),
                            leading = {
                                SettingsLeadingIcon(R.drawable.ic_delete, tint = MaterialTheme.colorScheme.error)
                            },
                        )
                    }
                }
            }
            item(key = "search.DiagnosticsImprovements.5") {
                SettingsExplainer(
                    stringResource(R.string.delete_audit_logs_subtitle),
                    // Merging keeps the hidden node and its text one node, so TalkBack skips the copy itself.
                    modifier = Modifier.semantics(mergeDescendants = true) { hideFromAccessibility() },
                )
            }
        }
    }
    if (auditPickerOpen) {
        SelectAuditLogExportDialog(
            appState = appState,
            onDismiss = { auditPickerOpen = false },
            onStaged = { archive ->
                auditPickerOpen = false
                export.offer(archive)
            },
        )
    }
    AuditLogExportFlow(
        appState = appState,
        confirmOpen = exportConfirmOpen,
        onConfirmOpenChange = { exportConfirmOpen = it },
        export = export,
        runAuditMutation = ::runAuditMutation,
    )
    if (deleteConfirmOpen) {
        ConfirmDialog(
            title = stringResource(R.string.diagnostics_clear_confirm_title),
            message = stringResource(R.string.diagnostics_clear_confirm_body),
            confirmLabel = stringResource(R.string.diagnostics_clear_confirm_action),
            onConfirm = {
                deleteConfirmOpen = false
                runAuditMutation { appState.deleteAuditLogs() }
            },
            onDismiss = { deleteConfirmOpen = false },
            destructive = true,
        )
    }
}

/**
 * The collection scope, exporter readiness and loading state as settings explainers; a read or save failure keeps
 * its error callout and Retry, inset to the same content line.
 */
@Suppress("FunctionNaming")
@Composable
private fun DiagnosticsDisclosure(appState: WhiteNoiseAppState) {
    val state = appState.diagnostics
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
        UsageDiagnosticsDisclosure()
        if (state.requiresChoice && state.snapshot?.settings?.previouslyEnabled == true) {
            SettingsExplainer(stringResource(R.string.usage_diagnostics_renew))
        }
        SettingsExplainer(
            stringResource(
                R.string.usage_diagnostics_status,
                stringResource(diagnosticsStatusLabel(state.snapshot?.status?.productAnalytics)),
                stringResource(diagnosticsStatusLabel(state.snapshot?.status?.telemetry)),
            ),
        )
        if (state.snapshot == null && !state.failed) {
            SettingsExplainer(stringResource(R.string.usage_diagnostics_loading))
        }
        if (state.failed) {
            Box(Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset)) {
                UsageDiagnosticsFailure(
                    busy = state.busy,
                    retry = { appState.launchMutation { appState.retryUsageDiagnostics() } },
                )
            }
        }
    }
}

/**
 * The acknowledged export, from staging one archive through to the destination the reader picks.
 *
 * [export] belongs to the app state, so staging and the document write report to whichever composition is showing
 * when they end; the archive handed to the document picker is saved with the picker's own launcher instead. That
 * launcher's result reaches only this composition or its recreation, so leaving composition with the picker open
 * releases the claim — a recreation's result claims it again for the write.
 */
@Suppress("FunctionNaming")
@Composable
private fun AuditLogExportFlow(
    appState: WhiteNoiseAppState,
    confirmOpen: Boolean,
    onConfirmOpenChange: (Boolean) -> Unit,
    export: AuditLogExportState,
    runAuditMutation: (suspend () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val chooserTitle = stringResource(R.string.export_audit_logs)
    val createDocument = remember { CreateAuditExportDocument() }
    // The archive the open document picker will write. Saved as a path, like the launcher's own request, so the
    // picker's result still finds it after the process restarts behind the picker.
    var pickerArchivePath by rememberSaveable { mutableStateOf<String?>(null) }
    // Reads the saved state itself, so a picker opened in the frame the screen leaves still releases its claim.
    DisposableEffect(export) { onDispose { if (pickerArchivePath != null) export.finish() } }
    val saveLauncher =
        rememberLauncherForActivityResult(createDocument) { uri ->
            val archive = pickerArchivePath?.let { File(it) }
            pickerArchivePath = null
            when {
                uri == null || archive == null -> export.finish()
                else ->
                    export.write(runAuditMutation) {
                        appState.saveAuditLogArchiveToDocument(context.contentResolver, archive, uri)
                    }
            }
        }
    if (confirmOpen) {
        AuditLogExportConsentDialog(
            onDismiss = { onConfirmOpenChange(false) },
            onConfirm = {
                if (export.inFlight) return@AuditLogExportConsentDialog
                onConfirmOpenChange(false)
                export.stage(runAuditMutation) { appState.prepareAuditLogArchiveForExport() }
            },
        )
    }
    export.stagedArchivePath?.let { path ->
        val file = File(path)
        AuditLogExportDestinationDialog(
            singleFile = auditLogExportMimeType(file) == AUDIT_LOG_JSONL_MIME_TYPE,
            onDismiss = export::finish,
            onSave = {
                pickerArchivePath = export.takeStagedArchive()
                runCatching { saveLauncher.launch(file) }
                    .onFailure {
                        pickerArchivePath = null
                        export.finish()
                        appState.present(R.string.toast_couldnt_save_audit_logs)
                    }
            },
            onShare = {
                export.finish()
                runCatching {
                    context.startActivity(auditLogShareChooserIntent(context, file, chooserTitle))
                }.onFailure { appState.present(R.string.toast_couldnt_export_audit_logs) }
            },
        )
    }
}

/** Uses the staged file's type and basename for the system document picker. */
private class CreateAuditExportDocument : ActivityResultContract<File, Uri?>() {
    /** Suggests the actual file name and MIME type to the document provider. */
    override fun createIntent(
        context: Context,
        input: File,
    ): Intent = ActivityResultContracts.CreateDocument(auditLogExportMimeType(input)).createIntent(context, input.name)

    /** Returns the destination only when the user completed the system picker. */
    override fun parseResult(
        resultCode: Int,
        intent: Intent?,
    ): Uri? = intent?.data?.takeIf { resultCode == Activity.RESULT_OK }
}

/** Writes the staged archive to the picked document, reporting the outcome to the reader. */
private suspend fun WhiteNoiseAppState.saveAuditLogArchiveToDocument(
    resolver: ContentResolver,
    archive: File,
    uri: Uri,
) {
    runCatchingCancellable {
        saveAuditLogArchive(
            archive = archive,
            openOutput = { resolver.openOutputStream(uri, "wt") },
            discardOutput = { discardAuditLogArchiveDocument(resolver, uri) },
        )
        // Success is transient: it auto-dismisses after a couple of seconds, where a failure stays
        // until the reader acknowledges it.
    }.onSuccess { presentTransient(R.string.toast_audit_logs_saved) }
        .onFailure { present(R.string.toast_couldnt_save_audit_logs) }
}

/** Where the staged archive goes: this device, or a recipient through the normal chooser. */
@Suppress("FunctionNaming")
@Composable
internal fun AuditLogExportDestinationDialog(
    onDismiss: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    singleFile: Boolean = false,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(stringResource(if (singleFile) R.string.export else R.string.export_audit_logs_destination_title))
        },
        text = {
            Text(
                stringResource(
                    if (singleFile) {
                        R.string.export_audit_logs_confirm_body
                    } else {
                        R.string.export_audit_logs_destination_body
                    },
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = {
                close(onSave)
            }, enabled = acceptsInput) { Text(stringResource(R.string.export_audit_logs_save)) }
        },
        dismissButton = {
            TextButton(onClick = {
                close(onShare)
            }, enabled = acceptsInput) { Text(stringResource(R.string.export_audit_logs_share)) }
        },
    )
}

/** Export requires an explicit acknowledgement that technical diagnostic data is sensitive. */
@Suppress("FunctionNaming")
@Composable
internal fun AuditLogExportConsentDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.export_audit_logs_confirm_title)) },
        text = { Text(stringResource(R.string.export_audit_logs_confirm_body)) },
        confirmButton = {
            TextButton(onClick = {
                close(onConfirm)
            }, enabled = acceptsInput) { Text(stringResource(R.string.export_audit_logs_confirm_action)) }
        },
        dismissButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
