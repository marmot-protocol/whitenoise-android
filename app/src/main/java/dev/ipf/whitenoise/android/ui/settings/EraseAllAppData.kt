@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.EraseAllOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.accountsLeftAfterErase
import dev.ipf.whitenoise.android.state.eraseAllFinishing
import dev.ipf.whitenoise.android.state.eraseEveryAccount
import dev.ipf.whitenoise.android.state.finishErasingDevice
import dev.ipf.whitenoise.android.state.forgetEraseAllFinishing
import dev.ipf.whitenoise.android.state.markEraseAllFinishing
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val ERASE_ALL_APP_DATA_TAG = "settings.erase_all_app_data"
internal const val ERASE_ALL_APP_DATA_CONTINUE_TAG = "settings.erase_all_app_data.continue"
internal const val ERASE_ALL_APP_DATA_CONFIRM_TAG = "settings.erase_all_app_data.confirm"

/** Which step of Erase all app data (#3661) Settings shows: the explanation sheet or the typed check. */
internal class EraseAllAppDataUiState {
    var sheet by mutableStateOf(false)
    var confirm by mutableStateOf(false)
    var input by mutableStateOf("")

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
                ui.input = ""
                ui.confirm = true
            },
            onDismiss = { ui.sheet = false },
        )
    }
    if (ui.confirm) {
        ProfileKeyWipeConfirmationDialog(
            input = ui.input,
            onInputChange = { ui.input = it },
            onDismiss = {
                ui.confirm = false
                ui.input = ""
            },
            onConfirm = {
                ui.confirm = false
                ui.input = ""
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
 * Whether App Lock is on, so erasing needs a fresh device-credential check first. App Lock without a screen lock is
 * off in effect, as Privacy shows it, so the erase follows the same rule.
 */
internal val WhiteNoiseAppState.eraseNeedsAuthentication: Boolean
    get() = appLock.required && appLock.credentialAvailable

/**
 * Returns the confirmed start of Erase all app data: with App Lock on it waits for a fresh device-credential check,
 * which fails closed when the check is cancelled, refused or cannot be shown.
 */
@Composable
internal fun rememberEraseAllAppDataStart(appState: WhiteNoiseAppState): () -> Unit {
    val challenge =
        rememberDeviceCredentialChallenge(R.string.erase_all_app_data_auth_title) {
            appState.present(R.string.toast_app_lock_screen_lock_required)
        }
    return {
        requestEraseAllAppData(appState.eraseNeedsAuthentication, challenge) { launchEraseAllAppData(appState) }
    }
}

/** Starts [launch] at once, or only once [challenge] accepts the device credential when [needsAuthentication]. */
internal fun requestEraseAllAppData(
    needsAuthentication: Boolean,
    challenge: RawKeyExportAuthentication,
    launch: () -> Unit,
) {
    if (needsAuthentication) challenge.request(launch) else launch()
}

/** A device erase cannot start during another wipe or sign-out. */
internal val WhiteNoiseAppState.canStartEraseAllAppData: Boolean
    get() = !wipeInProgress && !signOutInProgress && !eraseAllAppData.running

/**
 * Erases every account on the app's mutation scope, as Sign Out & Wipe does, since wiping the active account resets
 * navigation. A clean run clears Android's data at once, which stops the app. Otherwise the app-root sheet reports
 * the accounts that stayed or whose cleanup did not finish.
 */
internal fun launchEraseAllAppData(
    appState: WhiteNoiseAppState,
    eraseEveryAccount: suspend () -> EraseAllOutcome? = { appState.eraseEveryAccount() },
    finish: () -> Boolean = { appState.finishErasingDevice() },
    mark: () -> Boolean = { appState.markEraseAllFinishing() },
) {
    if (!appState.canStartEraseAllAppData) return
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
    erase.running = true
    appState.wipeInProgress = true
    appState.launchMutation {
        var keepMark = hadPendingMark
        runAccountWipeMutation(
            onUnconfirmed = { error ->
                Log.w("EraseAllAppData", "Erase outcome could not be confirmed: ${error.javaClass.simpleName}")
                appState.present(R.string.toast_wipe_outcome_unconfirmed, copyable = true)
            },
            onFinished = {
                // A run that MDK confirms kept an account must never clear Android's data later. An unreadable final
                // list keeps the mark, and the next launch reads the list again before it clears anything.
                if (!keepMark) appState.forgetEraseAllFinishing()
                appState.wipeInProgress = false
                erase.running = false
            },
        ) {
            val outcome = eraseEveryAccount()
            // A retry that cannot read the initial list leaves the prior finishing decision and report intact.
            keepMark = outcome?.let { it.accountsRemain != true } ?: hadPendingMark
            when {
                outcome == null -> {
                    erase.outcome = previousOutcome
                    appState.present(R.string.toast_couldnt_erase_all_app_data, copyable = true)
                }
                outcome.everyAccountErased && outcome.cleanupUnfinished.isEmpty() -> {
                    if (!resumeEraseAllAppData(appState, finish = finish)) {
                        erase.outcome = outcome.copy(accountsRemain = null)
                    }
                }
                else -> erase.outcome = outcome
            }
        }
    }
}

/**
 * Decides a pending Android clear using MDK's current account list. A post-wipe failure can leave the phase Ready
 * after its last account was removed; onboarding can still have saved accounts. An unreadable list leaves the mark
 * pending and returns false.
 */
internal suspend fun resumeEraseAllAppData(
    appState: WhiteNoiseAppState,
    onlyWhenIdle: Boolean = false,
    finish: () -> Boolean = { appState.finishErasingDevice() },
): Boolean {
    if (!appState.eraseAllFinishing) return true
    return appState.withAccountLifetime {
        val erase = appState.eraseAllAppData
        if (!appState.eraseAllFinishing || erase.deviceClearRequested) return@withAccountLifetime true
        if (appState.phase != AppPhase.Onboarding && appState.phase != AppPhase.Ready) return@withAccountLifetime false
        // Hold the lifetime from the read to the clear so a new account cannot appear between them.
        val accountsRemain = appState.accountsLeftAfterErase() ?: return@withAccountLifetime false
        // A confirmed run may claim the mark while startup's MDK read is suspended.
        if (onlyWhenIdle && (erase.running || erase.outcome != null)) return@withAccountLifetime false
        if (accountsRemain) {
            appState.forgetEraseAllFinishing()
        } else if (finish()) {
            erase.deviceClearRequested = true
        } else {
            appState.present(R.string.toast_couldnt_clear_app_data, copyable = true)
        }
        true
    }
}

/** Rechecks the account list after the cleanup report was read. An inconclusive check leaves Finish available. */
internal fun launchFinishEraseAllCleanup(
    appState: WhiteNoiseAppState,
    finish: () -> Boolean = { appState.finishErasingDevice() },
) {
    val erase = appState.eraseAllAppData
    if (erase.running || erase.outcome?.everyAccountErased != true) return
    erase.running = true
    appState.launchMutation {
        runAccountWipeMutation(
            onUnconfirmed = { erase.cleanupFinishUnconfirmed = true },
            onFinished = { erase.running = false },
        ) {
            if (resumeEraseAllAppData(appState, finish = finish)) {
                erase.outcome = null
            } else {
                erase.cleanupFinishUnconfirmed = true
            }
        }
    }
}

/** Explains what Erase all app data removes and what stays, then hands off to the typed confirmation. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun EraseAllAppDataSheet(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheetState, sheetState)
    WhiteNoiseModalBottomSheet(
        onDismissRequest = { terminal.close(onDismiss) },
        sheetState = sheetState,
    ) {
        Column(Modifier.fillMaxWidth().fadingVerticalScroll(rememberScrollState())) {
            WhiteNoiseSheetHeader(stringResource(R.string.erase_all_app_data))
            Column(
                Modifier.padding(horizontal = WhiteNoiseSheetInset).padding(bottom = WhiteNoiseSheetInset),
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
            ) {
                Text(stringResource(R.string.erase_all_app_data_sheet_intro))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        stringResource(R.string.sign_out_and_wipe_sheet_destroyed_heading),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    WipeBullet(stringResource(R.string.erase_all_app_data_sheet_destroyed_accounts))
                    WipeBullet(stringResource(R.string.erase_all_app_data_sheet_destroyed_keys))
                    WipeBullet(stringResource(R.string.erase_all_app_data_sheet_destroyed_relays))
                    WipeBullet(stringResource(R.string.erase_all_app_data_sheet_destroyed_device))
                }
                Text(
                    stringResource(R.string.erase_all_app_data_sheet_kept),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { terminal.close(onConfirm) },
                    modifier = Modifier.fillMaxWidth().testTag(ERASE_ALL_APP_DATA_CONTINUE_TAG),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    Icon(painterResource(R.drawable.ic_delete), contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.erase_all_app_data))
                }
            }
        }
    }
}
