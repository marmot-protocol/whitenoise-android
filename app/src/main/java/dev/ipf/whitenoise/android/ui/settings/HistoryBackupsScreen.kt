@file:Suppress("TooManyFunctions", "MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import dev.ipf.marmotkit.BackupRestorePhaseFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.HistoryBackupAction
import dev.ipf.whitenoise.android.state.HistoryBackupProblem
import dev.ipf.whitenoise.android.state.HistoryBackupStatus
import dev.ipf.whitenoise.android.state.HistoryBackupsController
import dev.ipf.whitenoise.android.state.HistoryBackupsState
import dev.ipf.whitenoise.android.state.HistoryRestoreProgress
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.historyBackupsAccess
import dev.ipf.whitenoise.android.state.signedInAccountEligible
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.common.ProtectDialogInput
import dev.ipf.whitenoise.android.ui.common.SecretSurfaceProtection
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WindowSecureFlag
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** What the History backups screen can ask its controller to do. */
internal class HistoryBackupsActions(
    val onTurnOn: () -> Unit = {},
    val onRotateWords: () -> Unit = onTurnOn,
    val onRevealWords: (onRevealed: () -> Unit) -> Unit = { it() },
    val onWordsWritten: () -> Unit = {},
    val onConfirm: (List<String>) -> Unit = {},
    val onCancelSetup: () -> Unit = {},
    val onTurnOff: () -> Unit = {},
    val onRestore: (String) -> Unit = {},
    val onCancelRestore: () -> Unit = {},
    val onRetry: () -> Unit = {},
)

/** Observable account and runtime changes replace the screen's controller; leaving forgets unconfirmed words. */
@Composable
internal fun rememberHistoryBackupsController(appState: WhiteNoiseAppState): HistoryBackupsController {
    val scope = rememberCoroutineScope()
    val eligible = appState.signedInAccountEligible()
    val controller =
        remember(appState.activeAccountRef, appState.runtimeGeneration, eligible) {
            HistoryBackupsController(appState.historyBackupsAccess(), scope, cleanupScope = appState.mutationsScope)
        }
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(controller) {
        controller.refresh()
        controller.watchRestore()
    }
    return controller
}

/**
 * Settings → Data & storage → History backups (#3655). The whole screen blocks screenshots because it shows or takes
 * recovery words.
 */
@Suppress("FunctionNaming")
@Composable
internal fun HistoryBackupsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    actionAuth: HistoryBackupsActionAuth? = null,
) {
    WindowSecureFlag()
    ProtectDialogInput {
        val controller = rememberHistoryBackupsController(appState)
        // Keyed by controller: an account or runtime change disposes every input and state of the old owner.
        key(controller) {
            val state by controller.state.collectAsState()
            val ownerKey = remember(controller) { appState.activeAccountRef to appState.runtimeGeneration }
            val auth = rememberHistoryBackupsActionAuth(appState, ownerKey, state.setup, actionAuth)
            val actions = rememberHistoryBackupsActions(controller, auth)
            HistoryBackupsContent(state, actions, onBack)
        }
    }
}

@Suppress("FunctionNaming")
@Composable
internal fun HistoryBackupsContent(
    state: HistoryBackupsState,
    actions: HistoryBackupsActions,
    onBack: () -> Unit,
) {
    SecretSurfaceProtection()
    ProtectDialogInput {
        val setup = state.setup
        if (setup != null) {
            RecoveryWordsSetupContent(setup, state, actions)
            return@ProtectDialogInput
        }
        var restoreOpen by rememberSaveable { mutableStateOf(state.restore != null) }
        var confirmTurnOff by remember { mutableStateOf(false) }
        // Typed restore words are composition-only: never saveable, cleared when this content leaves.
        val restoreWords = remember { TextFieldState() }
        val restoreOperation = state.restore?.operation
        LaunchedEffect(restoreOperation) {
            if (restoreOperation != null) restoreWords.clearText()
        }
        DisposableEffect(restoreWords) { onDispose { restoreWords.clearText() } }
        val showBackupActions =
            state.status != HistoryBackupStatus.Unavailable && state.status != HistoryBackupStatus.Loading
        SettingsScaffold(title = stringResource(R.string.history_backups), onBack = onBack) {
            SettingsList(modifier = Modifier.testTag("history_backups.list")) {
                item(key = "search.HistoryBackups.2") {
                    if (showBackupActions) {
                        SettingsExplainer(stringResource(R.string.history_backups_storage))
                        SettingsExplainer(stringResource(R.string.history_backups_restore_scope))
                    }
                    HistoryBackupsStatusGroup(state, actions, onTurnOff = { confirmTurnOff = true })
                }
                historyBackupsCallouts(state)
                if (showBackupActions) {
                    item(key = "search.HistoryBackups.4") {
                        HistoryBackupsRestoreSlot(
                            state = state,
                            restoreOpen = restoreOpen,
                            restoreWords = restoreWords,
                            actions = actions,
                            onOpenRestore = { restoreOpen = true },
                        )
                    }
                }
            }
        }
        if (confirmTurnOff) {
            HistoryBackupsTurnOffDialog(
                onConfirm = {
                    confirmTurnOff = false
                    actions.onTurnOff()
                },
                onDismiss = { confirmTurnOff = false },
            )
        }
    }
}

/** Shows the restore form when opened or active, otherwise the button to open it. */
@Suppress("FunctionNaming")
@Composable
private fun HistoryBackupsRestoreSlot(
    state: HistoryBackupsState,
    restoreOpen: Boolean,
    restoreWords: TextFieldState,
    actions: HistoryBackupsActions,
    onOpenRestore: () -> Unit,
) {
    if (restoreOpen || state.restore != null) {
        HistoryRestoreGroup(state, restoreWords, actions)
    } else {
        WhiteNoiseOutlinedButton(
            onClick = onOpenRestore,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                    .testTag("history_backups.open_restore"),
        ) { Text(stringResource(R.string.history_backups_restore)) }
    }
}

/** Overlay-protected confirmation before triggering the credential challenge to turn off backups. */
@Suppress("FunctionNaming")
@Composable
private fun HistoryBackupsTurnOffDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.history_backups_turn_off_title),
        message = stringResource(R.string.history_backups_turn_off_message),
        confirmLabel = stringResource(R.string.history_backups_turn_off),
        destructive = true,
        protectInput = true,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** Shows the backup status and actions available for the current account. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun HistoryBackupsStatusGroup(
    state: HistoryBackupsState,
    actions: HistoryBackupsActions,
    onTurnOff: () -> Unit,
) {
    val idle = state.running == null
    val status = state.status
    SettingsGroup(
        modifier = Modifier.testTag("history_backups.group"),
        destination = SettingsDetail.HistoryBackups,
        surface = "history-backups-controls",
    ) {
        row("status") { context ->
            if (status == HistoryBackupStatus.Off || status is HistoryBackupStatus.On) {
                val on = status is HistoryBackupStatus.On
                SettingsSwitch(
                    context = context,
                    title = stringResource(R.string.history_backups_status),
                    checked = on,
                    onCheckedChange = { if (it) actions.onTurnOn() else onTurnOff() },
                    enabled = idle,
                    subtitle =
                        stringResource(
                            if (on) historyBackupStatusText(status) else R.string.history_backups_online_summary,
                        ),
                    modifier = Modifier.testTag("history_backups.status"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_backup_restore) },
                )
            } else {
                SettingsValue(
                    context = context,
                    title = stringResource(R.string.history_backups_status),
                    value = stringResource(historyBackupStatusText(status)),
                    modifier = Modifier.testTag("history_backups.status"),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_backup_restore) },
                )
            }
        }
        when (status) {
            is HistoryBackupStatus.On -> {
                row("new_words") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(R.string.history_backups_new_words),
                        subtitle = stringResource(R.string.history_backups_new_words_detail),
                        onClick = actions.onRotateWords,
                        enabled = idle,
                        modifier = Modifier.testTag("history_backups.new_words"),
                        leading = { SettingsLeadingIcon(R.drawable.ic_refresh) },
                    )
                }
            }
            HistoryBackupStatus.LoadFailed ->
                row("retry") { context ->
                    SettingsAction(
                        context = context,
                        title = stringResource(R.string.history_backups_retry),
                        onClick = actions.onRetry,
                        enabled = idle,
                        modifier = Modifier.testTag("history_backups.retry"),
                        leading = { SettingsLeadingIcon(R.drawable.ic_refresh) },
                    )
                }
            HistoryBackupStatus.Loading, HistoryBackupStatus.Unavailable, HistoryBackupStatus.Off -> Unit
        }
    }
}

/** Displays account-level guidance above the restore controls. */
private fun LazyListScope.historyBackupsCallouts(state: HistoryBackupsState) {
    if (state.status == HistoryBackupStatus.Unavailable) {
        item(key = "history_backups.unavailable") {
            SettingsCallout(
                text = stringResource(R.string.history_backups_unavailable),
                modifier = Modifier.testTag("history_backups.unavailable"),
            )
        }
    }
    if ((state.status as? HistoryBackupStatus.On)?.thisDeviceWrites == true) {
        item(key = "history_backups.schedule") { SettingsExplainer(stringResource(R.string.history_backups_schedule)) }
    }
    val problem = state.problem
    if (problem != null &&
        problem != HistoryBackupProblem.Unavailable &&
        problem != HistoryBackupProblem.InvalidRestoreWords
    ) {
        item(key = "history_backups.problem") {
            SettingsCallout(
                text = stringResource(historyBackupProblemText(problem)),
                isError = true,
                modifier = Modifier.testTag("history_backups.problem").semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

/** Shows restore input or progress with the matching actions. */
@Suppress("FunctionNaming", "LongMethod")
@Composable
private fun HistoryRestoreGroup(
    state: HistoryBackupsState,
    words: TextFieldState,
    actions: HistoryBackupsActions,
) {
    val restore = state.restore
    val running = restore?.running == true
    // Fields sit on the screen canvas, like other settings forms, so their filled containers stay visible.
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        if (restore != null) {
            Text(
                text = historyRestoreProgressText(restore),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier =
                    Modifier
                        .testTag("history_backups.restore_progress")
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (running) {
            WhiteNoiseOutlinedButton(
                onClick = actions.onCancelRestore,
                enabled = state.running == null,
                modifier = Modifier.fillMaxWidth().testTag("history_backups.cancel_restore"),
            ) { Text(stringResource(R.string.history_backups_cancel_restore)) }
        } else {
            RecoveryWordsInput(
                state = words,
                label = stringResource(R.string.history_backups_restore_words),
                supporting = stringResource(R.string.history_backups_restore_words_help),
                error =
                    if (state.problem == HistoryBackupProblem.InvalidRestoreWords) {
                        stringResource(R.string.history_backups_problem_restore_words)
                    } else {
                        null
                    },
                enabled = state.running == null,
                modifier = Modifier.fillMaxWidth().testTag("history_backups.restore_words"),
            )
            val starting = state.running == HistoryBackupAction.BeginRestore
            WhiteNoiseButton(
                onClick = { actions.onRestore(words.text.toString()) },
                enabled = state.running == null && hasRestorableWordCount(words.text),
                loading = starting,
                loadingLabel = stringResource(R.string.history_backups_restoring),
                modifier = Modifier.fillMaxWidth().testTag("history_backups.restore"),
            ) { Text(stringResource(R.string.history_backups_restore)) }
        }
    }
}

/** MarmotKit makes 24-word phrases; backups set up before that still use 12 words. */
private val RESTORE_WORD_COUNTS = setOf(12, 24)

/** MDK validates spelling and checksum. Keep incomplete entries on the form. */
private fun hasRestorableWordCount(text: CharSequence): Boolean =
    text.indices.count { index ->
        !text[index].isWhitespace() && (index == 0 || text[index - 1].isWhitespace())
    } in RESTORE_WORD_COUNTS

/** Selects the localized label for the current backup status. */
internal fun historyBackupStatusText(status: HistoryBackupStatus): Int =
    when (status) {
        HistoryBackupStatus.Loading -> R.string.history_backups_status_loading
        HistoryBackupStatus.Unavailable -> R.string.history_backups_status_unavailable
        HistoryBackupStatus.Off -> R.string.history_backups_status_off
        is HistoryBackupStatus.On ->
            if (status.thisDeviceWrites) {
                R.string.history_backups_status_on_this_device
            } else {
                R.string.history_backups_status_on_other_device
            }
        HistoryBackupStatus.LoadFailed -> R.string.history_backups_status_failed
    }

/** Selects localized guidance for a backup or restore failure. */
internal fun historyBackupProblemText(problem: HistoryBackupProblem): Int =
    when (problem) {
        HistoryBackupProblem.Unavailable -> R.string.history_backups_unavailable
        HistoryBackupProblem.WrongWords -> R.string.history_backups_problem_wrong_words
        HistoryBackupProblem.Busy -> R.string.history_backups_problem_busy
        HistoryBackupProblem.RosterUnavailable -> R.string.history_backups_problem_roster
        HistoryBackupProblem.InvalidRestoreWords -> R.string.history_backups_problem_restore_words
        HistoryBackupProblem.RestoreBusy -> R.string.history_backups_problem_restore_busy
        HistoryBackupProblem.SetupExpired -> R.string.history_backups_problem_expired
        HistoryBackupProblem.Failed -> R.string.history_backups_problem_failed
    }

/** Formats the current restore phase and message counts. */
@Composable
private fun historyRestoreProgressText(restore: HistoryRestoreProgress): String {
    val count = restore.importedMessages.toInt()
    return when (restore.phase) {
        BackupRestorePhaseFfi.IDLE, BackupRestorePhaseFfi.DISCOVERING ->
            stringResource(R.string.history_restore_discovering)
        BackupRestorePhaseFfi.RESTORING -> stringResource(R.string.history_restore_restoring, count)
        BackupRestorePhaseFfi.COMPLETE -> stringResource(R.string.history_restore_complete, count)
        BackupRestorePhaseFfi.PARTIAL -> stringResource(R.string.history_restore_partial, count)
        BackupRestorePhaseFfi.UNAVAILABLE -> stringResource(R.string.history_restore_unavailable)
        BackupRestorePhaseFfi.CANCELLED -> stringResource(R.string.history_restore_cancelled, count)
    }
}
