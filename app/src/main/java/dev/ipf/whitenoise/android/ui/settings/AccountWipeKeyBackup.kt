@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/** The backup step that comes before the Sign out & wipe sheet when no saved copy of the key is recorded. */
internal const val WIPE_BACKUP_STEP_TAG = "profile_keys.wipe_backup_step"

/** The backup step's Save key action, which leaves the wipe for the key export. */
internal const val WIPE_BACKUP_SAVE_TAG = "profile_keys.wipe_backup_save"

/** The backup step's Wipe without saving action, which goes on to the sheet. */
internal const val WIPE_BACKUP_WIPE_TAG = "profile_keys.wipe_backup_wipe"

/**
 * The Sign out & wipe row's explanation. A key stored here needs a saved copy to sign in again (#6379). A signer
 * account's key is held by its signer, Amber or a remote signer on another device, and it signs in again through it.
 */
@StringRes
internal fun wipeExplanation(hasLocalKey: Boolean): Int =
    if (hasLocalKey) R.string.explanation_account_keys_wipe else R.string.explanation_account_keys_wipe_signer

/**
 * What Sign out & wipe shows before the typed keyword (#6379). An account whose key is stored on this device with no
 * saved copy recorded gets the backup step first, then the sheet, which promises a second sign-in only when a saved
 * copy is recorded. Save key ends the wipe and opens the export through [onSaveKey], so the export, with its own
 * credential check and file picker, finishes before any wipe is confirmed. [onContinue] opens the typed keyword.
 */
@Composable
internal fun AccountWipeExplanation(
    appState: WhiteNoiseAppState,
    onSaveKey: () -> Unit,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
) {
    val account = appState.activeAccount
    // Read once per opening: Save key closes this flow, so a later export cannot change it while it is shown.
    val noSavedCopy = remember(account) { appState.privateKeyReminders.noSavedCopyRecorded(account) }
    var backupStepPassed by remember { mutableStateOf(false) }
    if (noSavedCopy && !backupStepPassed) {
        UnsavedKeyWipeStep(
            onSaveKey = onSaveKey,
            onWipeAnyway = { backupStepPassed = true },
            onDismiss = onDismiss,
        )
    } else {
        SignOutAndWipeSheet(noSavedCopy = noSavedCopy, onConfirm = onContinue, onDismiss = onDismiss)
    }
}

/**
 * The backup step: White Noise has no record of a saved copy of this account's key, so it offers Save key first. Wipe
 * without saving goes on to the sheet, and Cancel or Back ends the wipe.
 */
@Composable
private fun UnsavedKeyWipeStep(
    onSaveKey: () -> Unit,
    onWipeAnyway: () -> Unit,
    onDismiss: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag(WIPE_BACKUP_STEP_TAG),
        title = { Text(stringResource(R.string.sign_out_and_wipe_backup_title)) },
        text = {
            Text(
                stringResource(R.string.sign_out_and_wipe_backup_body),
                modifier = Modifier.fadingVerticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            FlowRow(horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { close(onSaveKey) }, modifier = Modifier.testTag(WIPE_BACKUP_SAVE_TAG)) {
                    ProfileKeyActionLabel(stringResource(R.string.private_key_reminder_save), R.drawable.ic_download)
                }
                TextButton(onClick = { close(onWipeAnyway) }, modifier = Modifier.testTag(WIPE_BACKUP_WIPE_TAG)) {
                    ProfileKeyActionLabel(
                        stringResource(R.string.sign_out_and_wipe_backup_wipe),
                        R.drawable.ic_delete,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = dismiss) {
                ProfileKeyActionLabel(stringResource(R.string.cancel), R.drawable.ic_close)
            }
        },
    )
}
