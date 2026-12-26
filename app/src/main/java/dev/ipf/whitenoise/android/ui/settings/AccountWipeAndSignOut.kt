@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.SignOutCompletion
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.rethrowIfCancellation
import dev.ipf.whitenoise.android.state.retireDeviceUnlinkedNotice
import dev.ipf.whitenoise.android.state.scheduleAttachmentRemovalDrain
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTerminalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Sign out and wipe, in order: the backup step when no saved copy of the key is recorded, the explanatory sheet, the
 * typed keyword, then the device credential while App Lock is on, and only then the wipe (#6379, #6380). The
 * teardown spinner covers a running sign-out. [onSaveKey] opens the key export from the backup step.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Suppress("LongMethod")
@Composable
internal fun AccountWipeFlow(
    appState: WhiteNoiseAppState,
    ui: ProfileKeysUiState,
    onSaveKey: () -> Unit,
) {
    if (appState.signOutInProgress) {
        SignOutProgressDialog()
    }
    // Remembered here, not in the typed check, which closes before the device credential answers.
    val startWipe = rememberAccountWipeStart(appState)

    if (WIPE_ENGINE_FFI_AVAILABLE && ui.wipeSheet) {
        AccountWipeExplanation(
            appState = appState,
            onSaveKey = {
                ui.wipeSheet = false
                onSaveKey()
            },
            onContinue = {
                ui.wipeSheet = false
                ui.wipeConfirmInput = TextFieldState()
                ui.wipeConfirm = true
            },
            onDismiss = { ui.wipeSheet = false },
        )
    }

    if (WIPE_ENGINE_FFI_AVAILABLE && ui.wipeConfirm) {
        val requested = appState.activeAccountRef
        val epoch = appState.runtimeGeneration
        // Type-to-confirm gate (#348): the destructive confirm button stays
        // disabled until the user types the confirmation keyword. The match is
        // case-insensitive and ignores surrounding whitespace. This is the last
        // stop before the engine destroys the local DB, MLS state, keychain
        // entry, and relay key packages, so a single tap must not be enough.
        ProfileKeyWipeConfirmationDialog(
            input = ui.wipeConfirmInput,
            onDismiss = {
                ui.wipeConfirm = false
                ui.wipeConfirmInput = TextFieldState()
            },
            onConfirm = {
                ui.wipeConfirm = false
                ui.wipeConfirmInput = TextFieldState()
                // Run on the process-lifetime mutation scope, not this
                // screen's rememberCoroutineScope. signOutAndWipeActiveAccount
                // flips activeAccountRef partway through and keeps suspending
                // (push teardown, notification refresh); the account-change nav
                // reset in MainShell then pops AccountKeysScreen out of composition,
                // which would cancel a screen-scoped coroutine before the wipe
                // finishes and before the outcome is presented (#547).
                //
                // wipeInProgress (not signOutInProgress) drives the
                // app-root staged progress sheet (#350), which survives
                // that nav reset.
                if (requested != null) startWipe(requested, epoch)
            },
        )
    }
}

/**
 * Returns the start of a confirmed wipe of `requested` in runtime `epoch` (#6380), behind a device credential
 * prompt titled for this wipe. The prompt fails closed when cancelled, refused or unavailable.
 */
@Composable
private fun rememberAccountWipeStart(appState: WhiteNoiseAppState): (String, Int) -> Unit {
    val challenge =
        rememberDeviceCredentialChallenge(R.string.sign_out_and_wipe_auth_title) {
            appState.present(R.string.toast_app_lock_screen_lock_required)
        }
    return { requested, epoch -> appState.startAccountWipeAfterCredential(challenge, requested, epoch) }
}

/**
 * Starts the confirmed wipe of [requested] once [challenge] accepts the device credential while App Lock is on, or
 * at once with App Lock off. External signer accounts are asked too, since the wipe deletes their messages as well.
 * Admission is checked after the credential, so a wipe, erase or sign-out that began during the prompt wins.
 */
internal fun WhiteNoiseAppState.startAccountWipeAfterCredential(
    challenge: RawKeyExportAuthentication,
    requested: String,
    epoch: Int,
) = requestAfterDeviceCredential(wipeNeedsAuthentication, challenge) {
    if (canStartDestructiveWipe) launchAccountWipe(this, requested, epoch)
}

/**
 * Signs the active account out and wipes it on the process-lifetime scope, showing the app-root staged progress and
 * reporting the outcome. The typed confirmation runs on the app scope so navigation cannot interrupt cleanup.
 */
private fun launchAccountWipe(
    appState: WhiteNoiseAppState,
    requested: String,
    epoch: Int,
) {
    appState.wipeInProgress = true
    appState.launchMutation {
        var transitioned = false
        runAccountWipeMutation(
            onUnconfirmed = { error ->
                Log.w("AccountWipe", "Wipe outcome could not be confirmed: ${error.javaClass.simpleName}")
                appState.present(R.string.toast_wipe_outcome_unconfirmed, copyable = true)
            },
            onFinished = {
                appState.wipeInProgress = false
                if (transitioned) appState.scheduleAttachmentRemovalDrain()
            },
        ) {
            if (appState.activeAccountRef != requested || appState.runtimeGeneration != epoch) {
                return@runAccountWipeMutation
            }
            val report =
                try {
                    appState.signOutAndWipeActiveAccount()?.report
                } finally {
                    // Cleanup after the removal is published can still throw.
                    appState.retireDeviceUnlinkedNotice(requested)
                }
            transitioned = report != null
            if (report == null) {
                // Total FFI failure: nothing was wiped and the
                // runtime state was restored — this one is
                // worth a bug report, so keep it copyable.
                appState.present(R.string.toast_couldnt_wipe_account, copyable = true)
            } else if (report.clean) {
                appState.presentTransient(R.string.toast_signed_out_and_wiped)
            } else {
                // The app-root sheet lists native and Android cleanup failures.
                appState.pendingWipeReport = report
            }
        }
    }
}

/**
 * Stateless typed confirmation; the caller retains input and the destructive mutation scope. Sign Out & Wipe uses
 * the defaults, and Erase all app data passes its own wording, keyword and button. Its title scrolls with the body
 * (see [ProfileKeyWipeConfirmationBody]) so only the actions stay fixed.
 */
@Composable
internal fun ProfileKeyWipeConfirmationDialog(
    input: TextFieldState,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    title: String = stringResource(R.string.sign_out_and_wipe_confirm_title),
    body: String = stringResource(R.string.sign_out_and_wipe_confirm_body),
    confirmKeyword: String = stringResource(R.string.sign_out_and_wipe_confirm_keyword),
    confirmLabel: String = stringResource(R.string.wipe),
    confirmTag: String = "profile_keys.wipe_confirm",
) {
    val wipeConfirmed =
        input.text
            .toString()
            .trim()
            .equals(confirmKeyword, ignoreCase = true)
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(decorFitsSystemWindows = false),
        modifier = Modifier.systemBarsPadding().imePadding(),
        text = { ProfileKeyWipeConfirmationBody(title, body, confirmKeyword, input) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                enabled = wipeConfirmed,
                modifier = Modifier.testTag(confirmTag),
            ) {
                ProfileKeyActionLabel(
                    confirmLabel,
                    R.drawable.ic_delete,
                    color =
                        if (wipeConfirmed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        },
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
            ) {
                ProfileKeyActionLabel(stringResource(R.string.cancel), R.drawable.ic_close)
            }
        },
    )
}

/**
 * The wipe confirmation's scrolling body: [title], [body], keyword instruction and the [confirmKeyword] field.
 *
 * The title scrolls here instead of sitting in the dialog's fixed title slot. At 200% text on a narrow phone the
 * icon-bearing actions stack onto two rows, and with the keyboard open a fixed title would leave this body shorter
 * than the keyword field, so the field could never be fully on screen. The title keeps the title slot's style,
 * colour and 16 dp gap, so the dialog looks the same whenever nothing needs to scroll.
 */
@Composable
private fun ProfileKeyWipeConfirmationBody(
    title: String,
    body: String,
    confirmKeyword: String,
    input: TextFieldState,
) {
    Column(
        modifier = Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(body)
        Text(
            stringResource(R.string.sign_out_and_wipe_confirm_instruction, confirmKeyword),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        WhiteNoiseTextField(
            state = input,
            label = { Text(stringResource(R.string.sign_out_and_wipe_confirm_field_label)) },
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions =
                KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    autoCorrectEnabled = false,
                ),
        )
    }
}

/**
 * Blocks Back and outside interaction while the non-cancellable account teardown finishes, showing the themed
 * contained loading indicator over the window dim.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun SignOutProgressDialog() {
    Dialog(
        onDismissRequest = {},
        properties =
            DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                usePlatformDefaultWidth = false,
            ),
    ) {
        Box(
            Modifier.fillMaxSize().testTag("settings.sign_out_progress").exposePerformanceTestTags(),
            contentAlignment = Alignment.Center,
        ) {
            // The contained indicator brings its own themed container, so it reads over the dim layer in any theme.
            ContainedLoadingIndicator()
        }
    }
}

/**
 * Runs the confirmed sign-out on the mutation scope and reports its outcome. The Settings hub and
 * the keys screen share this so both entry points tear the account down identically.
 */
internal fun signOutActiveAccount(
    appState: WhiteNoiseAppState,
    deleteKeyPackages: Boolean,
) {
    if (appState.signOutInProgress || appState.wipeInProgress) return
    appState.signOutInProgress = true
    // Mutation scope, not the screen scope: signOutActiveAccount()
    // flips activeAccountRef before its disk-media wipe finishes,
    // and the account-change nav reset pops this screen — a
    // screen-scoped job would be cancelled mid-teardown.
    appState.launchMutation {
        var transitioned = false
        try {
            val completion = appState.signOutActiveAccount(deleteKeyPackages)
            transitioned = completion != null && completion != SignOutCompletion.AccountCleanupIncomplete
            when (completion) {
                SignOutCompletion.Complete -> appState.presentTransient(R.string.toast_signed_out)
                // Native local sign-out is confirmed, but its reply
                // was lost or reported relay cleanup failures. This
                // is informational and not copyable (#966); MDK
                // does not retain a retry queue for the deletions.
                SignOutCompletion.RelayCleanupIncomplete ->
                    appState.present(R.string.toast_signed_out_relay_cleanup_incomplete)
                // Local cleanup is incomplete or unconfirmed and the session is retained.
                SignOutCompletion.AccountCleanupIncomplete ->
                    appState.present(R.string.toast_couldnt_sign_out)
                // Native status confirmed the sign-out and the account is inactive, but
                // some of its local data could not be removed (#3626).
                SignOutCompletion.SignedOutLocalCleanupIncomplete ->
                    appState.present(R.string.toast_signed_out_local_cleanup_incomplete)
                null -> Unit
            }
        } finally {
            appState.signOutInProgress = false
            if (transitioned) appState.scheduleAttachmentRemovalDrain()
        }
    }
}

/**
 * Non-destructive sign-out sheet (#348, #349). Explains what stays on device
 * and what changes, offers the "Delete key packages from relays" toggle
 * (default ON — passed through to the engine `sign_out` FFI) as the shared
 * settings switch row, then performs the actual sign-out via [onConfirm].
 */
@Composable
@Suppress("LongMethod")
internal fun SignOutSheet(
    onConfirm: (deleteKeyPackages: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var deleteKeyPackages by remember { mutableStateOf(true) }
    WhiteNoiseTerminalBottomSheet(
        onDismiss = onDismiss,
        modifier = Modifier.exposePerformanceTestTags(),
    ) { terminal ->
        WhiteNoiseSheetHeader(stringResource(R.string.sign_out))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSheetInset).padding(bottom = WhiteNoiseSheetInset),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.sign_out_sheet_stays_heading),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    stringResource(R.string.sign_out_sheet_stays_body),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.sign_out_sheet_changes_heading),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    stringResource(R.string.sign_out_sheet_changes_body),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            SettingsSwitch(
                context = settingsRowContext(0, 1, MaterialTheme.colorScheme.surfaceContainerLowest),
                title = stringResource(R.string.sign_out_delete_key_packages_label),
                subtitle = stringResource(R.string.sign_out_delete_key_packages_help),
                explanation = stringResource(R.string.explanation_account_keys_signout_invitation_keys),
                checked = deleteKeyPackages,
                onCheckedChange = { deleteKeyPackages = it },
                modifier = Modifier.testTag("profile_keys.signout_invitation_keys"),
                leading = null,
            )
            WhiteNoiseButton(
                onClick = { terminal.close(deleteKeyPackages, onConfirm) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(painterResource(R.drawable.ic_logout), contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sign_out))
            }
        }
    }
}

/**
 * Destructive "Sign out & wipe" sheet (#348). Lists exactly what gets destroyed, then hands off to a type-to-confirm
 * dialog via [onConfirm]. It promises a second sign-in with the same key only when a saved copy is recorded, and
 * with [noSavedCopy] it says that none is (#6379). Only shown when the engine FFI exists
 * ([WIPE_ENGINE_FFI_AVAILABLE]).
 */
@Composable
internal fun SignOutAndWipeSheet(
    noSavedCopy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    DestructiveWipeSheet(
        copy =
            DestructiveWipeCopy(
                titleRes = R.string.sign_out_and_wipe,
                introRes = R.string.sign_out_and_wipe_sheet_intro,
                destroyedBullets =
                    listOf(
                        R.string.sign_out_and_wipe_sheet_destroyed_db,
                        R.string.sign_out_and_wipe_sheet_destroyed_keychain,
                        R.string.sign_out_and_wipe_sheet_destroyed_relays,
                    ),
                footerRes =
                    if (noSavedCopy) {
                        R.string.sign_out_and_wipe_sheet_no_saved_copy
                    } else {
                        R.string.sign_out_and_wipe_sheet_fresh_start
                    },
            ),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
    )
}

/** Shared destructive explanation modal sheet: scrollable header, intro, loss bullets, footer and error button. */
@Composable
internal fun DestructiveWipeSheet(
    copy: DestructiveWipeCopy,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmModifier: Modifier = Modifier,
) {
    WhiteNoiseTerminalBottomSheet(onDismiss = onDismiss) { terminal ->
        Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
            DestructiveWipeBody(
                copy = copy,
                onConfirm = { terminal.close(onConfirm) },
                confirmModifier = confirmModifier,
            )
        }
    }
}

/** Copy shown inside a destructive wipe explanation sheet before the typed confirmation gate. */
internal data class DestructiveWipeCopy(
    val titleRes: Int,
    val introRes: Int,
    val destroyedBullets: List<Int>,
    val footerRes: Int,
)

/** Shared destructive explanation layout: header, intro, loss bullets, footer note and error-tinted button. */
@Composable
internal fun DestructiveWipeBody(
    copy: DestructiveWipeCopy,
    onConfirm: () -> Unit,
    confirmModifier: Modifier = Modifier,
) {
    WhiteNoiseSheetHeader(stringResource(copy.titleRes))
    Column(
        Modifier.padding(horizontal = WhiteNoiseSheetInset).padding(bottom = WhiteNoiseSheetInset),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
    ) {
        Text(stringResource(copy.introRes))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.sign_out_and_wipe_sheet_destroyed_heading),
                style = MaterialTheme.typography.titleSmall,
            )
            copy.destroyedBullets.forEach { bulletRes ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("\u2022", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(stringResource(bulletRes), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Text(stringResource(copy.footerRes), color = MaterialTheme.colorScheme.onSurfaceVariant)
        OutlinedButton(
            onClick = onConfirm,
            modifier = Modifier.fillMaxWidth().then(confirmModifier),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Icon(painterResource(R.drawable.ic_delete), contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(copy.titleRes))
        }
    }
}

/**
 * Keeps admitted wipe errors distinct from confirmed native outcomes, without retrying destructive work.
 * Native cleanup can fail after destructive work; every non-cancellation failure has an unconfirmed outcome.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun runAccountWipeMutation(
    onUnconfirmed: (Exception) -> Unit,
    onFinished: () -> Unit,
    mutation: suspend () -> Unit,
) {
    try {
        mutation()
    } catch (error: Exception) {
        rethrowIfCancellation(error)
        onUnconfirmed(error)
    } finally {
        onFinished()
    }
}
