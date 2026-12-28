@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.DeviceEraseResult
import dev.ipf.whitenoise.android.state.EraseAllOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountsLeftAfterErase
import dev.ipf.whitenoise.android.state.eraseAllFinishing
import dev.ipf.whitenoise.android.state.eraseEveryAccount
import dev.ipf.whitenoise.android.state.finishErasingDevice
import dev.ipf.whitenoise.android.state.finishWipeTransition
import dev.ipf.whitenoise.android.state.forgetEraseAllFinishing
import dev.ipf.whitenoise.android.state.markEraseAllFinishing
import dev.ipf.whitenoise.android.state.readPendingEraseCleanup
import dev.ipf.whitenoise.android.state.savePendingEraseCleanup

internal const val ERASE_ALL_APP_DATA_TAG = "settings.erase_all_app_data"
internal const val ERASE_ALL_APP_DATA_CONTINUE_TAG = "settings.erase_all_app_data.continue"
internal const val ERASE_ALL_APP_DATA_CONFIRM_TAG = "settings.erase_all_app_data.confirm"

/** Which step of Erase all app data (#3661) Settings shows: the explanation sheet or the typed check. */
internal class EraseAllAppDataUiState {
    var sheet by mutableStateOf(false)
    var confirm by mutableStateOf(false)
    var input by mutableStateOf(TextFieldState())

    fun open() {
        sheet = true
    }
}

/** The destructive Data & storage row that starts Erase all app data. */
@Composable
internal fun EraseAllAppDataAction(
    context: SettingsRowContext,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    SettingsAction(
        context = context,
        title = stringResource(R.string.erase_all_app_data),
        subtitle = stringResource(R.string.erase_all_app_data_detail),
        explanation = stringResource(R.string.explanation_privacy_erase_all_app_data),
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.testTag(ERASE_ALL_APP_DATA_TAG),
        destructive = true,
        leading = { SettingsLeadingIcon(R.drawable.ic_delete, tint = MaterialTheme.colorScheme.error) },
    )
}

/**
 * The sheet that lists what is removed, then the typed confirmation. [onConfirmed] runs only after the keyword is
 * typed and the destructive button is pressed; it asks for App Lock authentication before anything is erased.
 */
@Composable
internal fun EraseAllAppDataFlow(
    ui: EraseAllAppDataUiState,
    onConfirmed: () -> Unit,
) {
    if (ui.sheet) {
        EraseAllAppDataSheet(
            onConfirm = {
                ui.sheet = false
                ui.input = TextFieldState()
                ui.confirm = true
            },
            onDismiss = { ui.sheet = false },
        )
    }
    if (ui.confirm) {
        ProfileKeyWipeConfirmationDialog(
            input = ui.input,
            onDismiss = {
                ui.confirm = false
                ui.input = TextFieldState()
            },
            onConfirm = {
                ui.confirm = false
                ui.input = TextFieldState()
                onConfirmed()
            },
            title = stringResource(R.string.erase_all_app_data_confirm_title),
            body = stringResource(R.string.erase_all_app_data_confirm_body),
            confirmKeyword = stringResource(R.string.erase_all_app_data_confirm_keyword),
            confirmLabel = stringResource(R.string.erase),
            confirmTag = ERASE_ALL_APP_DATA_CONFIRM_TAG,
        )
    }
}

/**
 * Whether App Lock is on, so a destructive wipe, Erase all app data or Sign out & wipe, needs a fresh
 * device-credential check first. App Lock without a screen lock is off in effect, as Privacy shows it, so both wipes
 * follow the same rule.
 */
internal val WhiteNoiseAppState.wipeNeedsAuthentication: Boolean
    get() = appLock.required && appLock.credentialAvailable

/**
 * Returns the confirmed start of Erase all app data: with App Lock on it waits for a fresh device-credential check,
 * which fails closed when the check is cancelled, refused or cannot be shown. [onFailed] gets the reason for each
 * check that does not go through, shown as the app's notice unless the caller shows it where the user is looking.
 */
@Composable
internal fun rememberEraseAllAppDataStart(
    appState: WhiteNoiseAppState,
    onFailed: (Int) -> Unit = { appState.present(it) },
): () -> Unit {
    val challenge = rememberDeviceCredentialChallenge(R.string.erase_all_app_data_auth_title, onFailed)
    return {
        requestAfterDeviceCredential(appState.wipeNeedsAuthentication, challenge) { launchEraseAllAppData(appState) }
    }
}

/**
 * Starts [launch] at once, or only once [challenge] accepts the device credential when [needsAuthentication]. Both
 * destructive wipes use it, so a cancelled, refused or unavailable check starts nothing.
 */
internal fun requestAfterDeviceCredential(
    needsAuthentication: Boolean,
    challenge: RawKeyExportAuthentication,
    launch: () -> Unit,
) {
    if (needsAuthentication) challenge.request(launch) else launch()
}

/** Neither an account wipe nor a device erase can start during another wipe, sign-out or erase. */
internal val WhiteNoiseAppState.canStartDestructiveWipe: Boolean
    get() = !wipeInProgress && !signOutInProgress && !eraseAllAppData.running

/**
 * Erases every account on the app's mutation scope, as Sign Out & Wipe does, since wiping the active account resets
 * navigation. A clean run clears Android's data when the app can finish platform cleanup. The app-root sheet reports
 * the accounts that stayed or whose cleanup did not finish.
 */
internal fun launchEraseAllAppData(
    appState: WhiteNoiseAppState,
    eraseEveryAccount: suspend () -> EraseAllOutcome? = { appState.eraseEveryAccount() },
    finish: suspend () -> DeviceEraseResult = { appState.finishErasingDevice() },
    mark: () -> Boolean = { appState.markEraseAllFinishing() },
) {
    if (!appState.canStartDestructiveWipe) return
    val hadPendingMark = appState.eraseAllFinishing
    // Marked before the first wipe: a process that dies once the last account is gone finishes the clear at the
    // next launch, and a launch that still finds an account drops the mark. Without the mark nothing starts.
    if (!hadPendingMark && !mark()) {
        appState.present(R.string.toast_couldnt_erase_all_app_data, copyable = true)
        return
    }
    val erase = appState.eraseAllAppData
    val previousOutcome = erase.outcome
    erase.outcome = null
    erase.cleanupFinishUnconfirmed = false
    erase.cleanupFinishAwaitingWindow = false
    erase.running = true
    appState.wipeInProgress = true
    appState.launchMutation {
        var keepMark = hadPendingMark
        var transitioned = false
        runAccountWipeMutation(
            onUnconfirmed = { error ->
                Log.w("EraseAllAppData", "Erase outcome could not be confirmed: ${error.javaClass.simpleName}")
                appState.present(R.string.toast_wipe_outcome_unconfirmed, copyable = true)
            },
            onFinished = {
                // A run that MDK confirms kept an account must never clear Android's data later. An unreadable final
                // list keeps the mark, and the next launch reads the list again before it clears anything.
                if (!keepMark) appState.forgetEraseAllFinishing()
                appState.finishWipeTransition(transitioned)
                erase.running = false
            },
        ) {
            val outcome =
                eraseEveryAccount()?.includingEarlierFailures(previousOutcome ?: appState.readPendingEraseCleanup())
            transitioned = outcome != null
            // A retry that cannot read the initial list leaves the prior finishing decision and report intact.
            keepMark = outcome?.let { it.accountsRemain != true } ?: hadPendingMark
            when {
                outcome == null -> {
                    erase.outcome = previousOutcome
                    appState.present(R.string.toast_couldnt_erase_all_app_data, copyable = true)
                }
                outcome.everyAccountErased && outcome.cleanupUnfinished.isEmpty() -> {
                    val result =
                        resumeEraseAllAppData(appState) {
                            appState.savePendingEraseCleanup(outcome)
                            finish()
                        }
                    if (result == EraseResumeResult.Unconfirmed) erase.outcome = outcome.copy(accountsRemain = null)
                }
                else -> {
                    if (keepMark) appState.savePendingEraseCleanup(outcome)
                    erase.outcome = outcome
                }
            }
        }
    }
}

/** A retry only sees accounts still on the device. Keep earlier cleanup failures visible until Finish. */
private fun EraseAllOutcome.includingEarlierFailures(previous: EraseAllOutcome?): EraseAllOutcome {
    val earlier = previous?.cleanupUnfinished.orEmpty()
    if (earlier.isEmpty()) return this
    val currentLabels = accounts.mapTo(mutableSetOf()) { it.label }
    return copy(accounts = accounts + earlier.filterNot { it.label in currentLabels })
}

/** Whether the pending erase needs another account read or window before it can finish. */
internal enum class EraseResumeResult {
    Handled,
    Unconfirmed,
    AwaitingWindow,
}

/**
 * Decides a pending Android clear using MDK's current account list. A post-wipe failure can leave the phase Ready
 * after its last account was removed; onboarding can still have saved accounts. An unreadable list leaves the mark
 * pending. Idle recovery restores the report unless the recorded wipe was clean.
 */
internal suspend fun resumeEraseAllAppData(
    appState: WhiteNoiseAppState,
    onlyWhenIdle: Boolean = false,
    finish: suspend () -> DeviceEraseResult = { appState.finishErasingDevice() },
): EraseResumeResult {
    if (!appState.eraseAllFinishing) return EraseResumeResult.Handled
    return appState.withAccountLifetime {
        val erase = appState.eraseAllAppData
        if (!appState.eraseAllFinishing || erase.deviceClearRequested) {
            return@withAccountLifetime EraseResumeResult.Handled
        }
        if (appState.phase != AppPhase.Onboarding && appState.phase != AppPhase.Ready) {
            return@withAccountLifetime EraseResumeResult.Unconfirmed
        }
        // Hold the lifetime from the read to the clear so a new account cannot appear between them.
        val accountsRemain =
            appState.accountsLeftAfterErase() ?: return@withAccountLifetime EraseResumeResult.Unconfirmed
        // A confirmed run may claim the mark while startup's MDK read is suspended.
        if (onlyWhenIdle && (erase.running || erase.outcome != null)) {
            return@withAccountLifetime EraseResumeResult.Unconfirmed
        }
        if (accountsRemain) {
            appState.forgetEraseAllFinishing()
        } else if (onlyWhenIdle && restoreEraseCleanupReport(appState)) {
            return@withAccountLifetime EraseResumeResult.Handled
        } else {
            return@withAccountLifetime reportDeviceEraseResult(appState, finish())
        }
        EraseResumeResult.Handled
    }
}

/** Records the Android result while the account lifetime is still held. */
private fun reportDeviceEraseResult(
    appState: WhiteNoiseAppState,
    result: DeviceEraseResult,
): EraseResumeResult {
    when (result) {
        DeviceEraseResult.Requested -> appState.eraseAllAppData.deviceClearRequested = true
        DeviceEraseResult.Refused -> appState.present(R.string.toast_couldnt_clear_app_data, copyable = true)
        DeviceEraseResult.AwaitingWindow -> return EraseResumeResult.AwaitingWindow
    }
    return EraseResumeResult.Handled
}

/** Restores unfinished or unconfirmed cleanup before allowing the user to finish erasing. */
private fun restoreEraseCleanupReport(appState: WhiteNoiseAppState): Boolean {
    val pending = appState.readPendingEraseCleanup()
    if (pending?.accounts?.isEmpty() == true) return false
    appState.eraseAllAppData.cleanupFinishUnconfirmed = pending == null
    appState.eraseAllAppData.outcome = pending ?: EraseAllOutcome(emptyList(), accountsRemain = false)
    return true
}

/** Rechecks the account list after the cleanup report was read. An inconclusive check leaves Finish available. */
internal fun launchFinishEraseAllCleanup(
    appState: WhiteNoiseAppState,
    finish: suspend () -> DeviceEraseResult = { appState.finishErasingDevice() },
) {
    val erase = appState.eraseAllAppData
    if (erase.running || erase.outcome?.everyAccountErased != true) return
    erase.running = true
    appState.launchMutation {
        runAccountWipeMutation(
            onUnconfirmed = {
                erase.cleanupFinishAwaitingWindow = false
                erase.cleanupFinishUnconfirmed = true
            },
            onFinished = { erase.running = false },
        ) {
            val result = resumeEraseAllAppData(appState, finish = finish)
            erase.cleanupFinishAwaitingWindow = result == EraseResumeResult.AwaitingWindow
            erase.cleanupFinishUnconfirmed = result == EraseResumeResult.Unconfirmed
            if (result == EraseResumeResult.Handled) erase.outcome = null
        }
    }
}

/** Explains what Erase all app data removes and what stays, then hands off to the typed confirmation. */
@Composable
internal fun EraseAllAppDataSheet(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    DestructiveWipeSheet(
        copy =
            DestructiveWipeCopy(
                titleRes = R.string.erase_all_app_data,
                introRes = R.string.erase_all_app_data_sheet_intro,
                destroyedBullets =
                    listOf(
                        R.string.erase_all_app_data_sheet_destroyed_accounts,
                        R.string.erase_all_app_data_sheet_destroyed_keys,
                        R.string.erase_all_app_data_sheet_destroyed_relays,
                        R.string.erase_all_app_data_sheet_destroyed_device,
                    ),
                footerRes = R.string.erase_all_app_data_sheet_kept,
            ),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmModifier = Modifier.testTag(ERASE_ALL_APP_DATA_CONTINUE_TAG),
    )
}
