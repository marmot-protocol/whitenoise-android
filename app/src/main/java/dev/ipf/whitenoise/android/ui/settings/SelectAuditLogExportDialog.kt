package dev.ipf.whitenoise.android.ui.settings

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.snap
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AuditLogFileFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.listAuditLogExportCandidates
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.state.stageSelectedAuditLogs
import dev.ipf.whitenoise.android.ui.common.DialogToggleControl
import dev.ipf.whitenoise.android.ui.common.SurfaceMotion
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogToggleRow
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.Date

private enum class AuditLogPickerBodyState { Loading, Error, Empty, Files }

/** Loads the audit file inventory only while the picker is open. */
@Suppress("FunctionNaming")
@Composable
internal fun SelectAuditLogExportDialog(
    appState: WhiteNoiseAppState,
    onDismiss: () -> Unit,
    onStaged: (File) -> Unit,
) {
    val generation = appState.runtimeGeneration
    val owner = Triple(appState, appState.activeAccountRef, generation)
    val scope = key(owner) { rememberCoroutineScope() }
    var result by remember(owner) { mutableStateOf<Result<List<AuditLogFileFfi>>?>(null) }
    var attempt by remember(owner) { mutableStateOf(0) }
    var exporting by remember(owner) { mutableStateOf(false) }
    LaunchedEffect(owner, attempt) {
        result = runCatchingCancellable { appState.listAuditLogExportCandidates() }
    }
    AuditLogPickerDialog(
        result = result,
        exporting = exporting,
        onDismiss = onDismiss,
        ownerKey = owner,
        onExport = { selectedPaths ->
            if (!exporting) {
                launchAuditLogExportStage(
                    scope = scope,
                    setExporting = { exporting = it },
                    isOwnerCurrent = {
                        owner == Triple(appState, appState.activeAccountRef, appState.runtimeGeneration)
                    },
                    stage = { appState.stageSelectedAuditLogs(selectedPaths) },
                    onFailure = { result = Result.failure(it) },
                    onStaged = onStaged,
                )
            }
        },
        onRetry = {
            result = null
            attempt++
        },
    )
}

/**
 * Selects whole files by date and size without opening their contents in the UI. Loading and exporting use the
 * Material expressive loading indicator that settings rows show while busy.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming")
@Composable
internal fun AuditLogPickerDialog(
    result: Result<List<AuditLogFileFfi>>?,
    exporting: Boolean,
    onDismiss: () -> Unit,
    onExport: PopupSurfaceMotion.(Set<String>) -> Unit,
    onRetry: () -> Unit,
    ownerKey: Any? = LocalSettingsCardMorph.current,
) {
    val files = result?.getOrNull().orEmpty()
    var selected by remember(result) { mutableStateOf(emptySet<String>()) }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        ownerKey = ownerKey,
        dismissEnabled = { !exporting },
        title = { Text(stringResource(R.string.choose_audit_files)) },
        text = {
            AuditLogPickerBody(
                result = result,
                files = files,
                selected = selected,
                enabled = !exporting && acceptsInput,
                onToggle = { path, checked ->
                    selected = if (checked) selected + path else selected - path
                },
            )
        },
        confirmButton = {
            if (result?.isFailure == true) {
                TextButton(
                    onClick = onRetry,
                    enabled = acceptsInput && !exporting,
                ) { Text(stringResource(R.string.retry)) }
            } else {
                TextButton(
                    onClick = { onExport.invoke(this, selected) },
                    enabled =
                        selected.isNotEmpty() && !exporting && acceptsInput,
                ) {
                    if (exporting) {
                        LoadingIndicator(
                            modifier = Modifier.size(AuditLogPickerProgressSize).testTag(AUDIT_EXPORT_SPINNER_TAG),
                        )
                        Spacer(Modifier.width(WhiteNoiseSpacing.Related))
                    }
                    Text(stringResource(R.string.export))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                close(onDismiss)
            }, enabled = !exporting && acceptsInput) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Suppress("FunctionNaming")
@Composable
private fun AuditLogPickerBody(
    result: Result<List<AuditLogFileFfi>>?,
    files: List<AuditLogFileFfi>,
    selected: Set<String>,
    enabled: Boolean,
    onToggle: (String, Boolean) -> Unit,
) {
    val bodyState =
        when {
            result == null -> AuditLogPickerBodyState.Loading
            result.isFailure -> AuditLogPickerBodyState.Error
            files.isEmpty() -> AuditLogPickerBodyState.Empty
            else -> AuditLogPickerBodyState.Files
        }
    val motion = rememberSystemAnimationsEnabled()
    AnimatedContent(
        targetState = bodyState,
        transitionSpec = {
            if (!motion) {
                (EnterTransition.None togetherWith ExitTransition.None)
                    .using(SizeTransform(clip = true) { _, _ -> snap() })
            } else {
                (fadeIn(SurfaceMotion.Open.spec()) togetherWith fadeOut(SurfaceMotion.Close.spec()))
                    .using(SizeTransform(clip = true) { _, _ -> SurfaceMotion.Open.spec() })
            }
        },
        label = "audit-log-picker-body",
    ) { state ->
        when (state) {
            AuditLogPickerBodyState.Loading -> LoadingIndicator()
            AuditLogPickerBodyState.Error -> Text(stringResource(R.string.toast_couldnt_export_audit_logs))
            AuditLogPickerBodyState.Empty -> Text(stringResource(R.string.toast_no_audit_logs_to_export))
            AuditLogPickerBodyState.Files ->
                WhiteNoiseLazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = AuditLogPickerMaxHeight)) {
                    items(files, key = { it.path }) { file ->
                        AuditLogPickerRow(file, file.path in selected, enabled = enabled) { checked ->
                            onToggle(file.path, checked)
                        }
                    }
                }
        }
    }
}

/**
 * Presents one selectable file on the shared dialog check row: date and size over the file name, kept to one line
 * with the middle elided. The check box is decorative, so the row is the single accessibility target.
 */
@Suppress("FunctionNaming")
@Composable
private fun AuditLogPickerRow(
    file: AuditLogFileFfi,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val details =
        remember(context, file.modifiedAtMs, file.sizeBytes) {
            val dateTime =
                file.modifiedAtMs?.let {
                    val date = Date(it.toLong())
                    val day = DateFormat.getMediumDateFormat(context).format(date)
                    val time = DateFormat.getTimeFormat(context).format(date)
                    "$day $time"
                }
            val size = Formatter.formatShortFileSize(context, file.sizeBytes.toLong()).replace(' ', '\u00a0')
            listOfNotNull(dateTime, size).joinToString(" · ")
        }
    WhiteNoiseDialogToggleRow(
        title = details,
        checked = checked,
        onCheckedChange = onCheckedChange,
        control = DialogToggleControl.Checkbox,
        subtitle = file.fileName,
        subtitleMaxLines = 1,
        subtitleOverflow = TextOverflow.MiddleEllipsis,
        enabled = enabled,
    )
}

/** Runs export staging and keeps the busy spinner up until the dialog exit finishes. */
internal fun PopupSurfaceMotion.launchAuditLogExportStage(
    scope: CoroutineScope,
    setExporting: (Boolean) -> Unit,
    isOwnerCurrent: () -> Boolean,
    stage: suspend () -> File,
    onFailure: (Throwable) -> Unit,
    onStaged: (File) -> Unit,
) {
    setExporting(true)
    scope.launch {
        var closingWithStage = false
        try {
            val staged = runCatchingCancellable { stage() }
            if (isOwnerCurrent()) {
                staged
                    .onSuccess { file ->
                        closingWithStage = true
                        close {
                            if (isOwnerCurrent()) onStaged(file)
                            setExporting(false)
                        }
                    }.onFailure(onFailure)
            }
        } finally {
            if (!closingWithStage) setExporting(false)
        }
    }
}

internal const val AUDIT_EXPORT_SPINNER_TAG = "audit.export.spinner"
private val AuditLogPickerMaxHeight = 320.dp
private val AuditLogPickerProgressSize = 16.dp
