@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockMethod
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.DeviceEraseResult
import dev.ipf.whitenoise.android.state.clearAndroidAppData
import dev.ipf.whitenoise.android.state.isStrongBiometricAvailable
import dev.ipf.whitenoise.android.state.requestBiometricShortcutUnlock
import dev.ipf.whitenoise.android.state.runCatchingException
import dev.ipf.whitenoise.android.state.submitPasscodeUnlock
import kotlinx.coroutines.launch

/** Live controller adapter that feeds [AppLockPasscodeCover] from [AppLockController]. */
@Composable
internal fun AppLockPasscodeLiveCover(
    appLock: AppLockController,
    evaluating: Boolean,
    error: AppText?,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lockout = rememberPasscodeLockoutDisplay(appLock)
    val strongBioAvailable = remember(context) { isStrongBiometricAvailable(context) }
    val state =
        AppLockPasscodeCoverState(
            kind = appLock.passcode.kind,
            verifying = appLock.passcode.verifying,
            storageUnavailable = appLock.passcode.storageUnavailable,
            restartRequired = appLock.method == AppLockMethod.Corrupt,
            biometricInvalidated = appLock.passcode.biometricInvalidated,
            canOfferBiometrics =
                appLock.passcode.canOfferBiometricShortcut(strongBioAvailable) && lockout.remainingMillis == 0L,
            lockoutRemainingMillis = lockout.remainingMillis,
            lockoutAnnouncement = lockout.announcement,
            error = error,
        )
    AppLockPasscodeCover(
        state = state,
        evaluating = evaluating,
        onSubmitPasscode = { candidate ->
            scope.launch { appLock.submitPasscodeUnlock(candidate) }
        },
        onUseBiometrics = { appLock.requestBiometricShortcutUnlock() },
        onRetryStorage = { appLock.refreshCredentialAvailability() },
        onConfirmLocalErase = { clearAndroidAppData(context) },
    )
}

/**
 * Opaque, secure White Noise passcode lock screen.
 *
 * Keeps the protected shell uncomposed, protects input with [WindowSecureFlag], avoids live-region countdown
 * chatter, and bounds forgotten-passcode recovery strictly to local device-data clearing.
 */
@Suppress("LongParameterList")
@Composable
internal fun AppLockPasscodeCover(
    state: AppLockPasscodeCoverState,
    evaluating: Boolean = false,
    onSubmitPasscode: (String) -> Unit,
    onUseBiometrics: () -> Unit = {},
    onRetryStorage: () -> Unit = {},
    onConfirmLocalErase: suspend () -> DeviceEraseResult = { DeviceEraseResult.Refused },
) {
    WindowSecureFlag()
    val context = LocalContext.current
    val input = remember { TextFieldState() }
    var forgotStep by remember { mutableStateOf(ForgotPasscodeStep.None) }
    val eraseKeywordInput = remember { TextFieldState() }

    DisposableEffect(Unit) {
        onDispose {
            input.clearSecretText()
            eraseKeywordInput.clearSecretText()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        input.clearSecretText()
        eraseKeywordInput.clearSecretText()
        forgotStep = ForgotPasscodeStep.None
    }

    val submit: () -> Unit = {
        val candidate = input.text.toString()
        if (candidate.isNotEmpty() && state.inputEnabled) {
            input.clearSecretText()
            onSubmitPasscode(candidate)
        }
    }

    PasscodeCoverSurface(state, evaluating) {
        AppLockPasscodeInputSection(
            state = state,
            input = input,
            onSubmit = submit,
            onUseBiometrics = onUseBiometrics,
            onRetryStorage = onRetryStorage,
        )
        TextButton(
            onClick = { forgotStep = ForgotPasscodeStep.Explain },
            enabled = !state.verifying,
            modifier = Modifier.testTag("app.lock.forgot"),
        ) {
            Text(
                text = stringResource(R.string.app_lock_forgot_passcode),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
        }
    }

    ForgotPasscodeLocalEraseDialogs(
        step = forgotStep,
        keywordInput = eraseKeywordInput,
        onStepChange = { next ->
            eraseKeywordInput.clearSecretText()
            if (forgotStep != ForgotPasscodeStep.None) forgotStep = next
        },
        onConfirmErase = onConfirmLocalErase,
        onOpenAppSettings = { openAppDetailsSettings(context) },
    )
}

/** Draws the opaque cover and keeps passcode actions hidden while a foreground check is pending. */
@Composable
private fun PasscodeCoverSurface(
    state: AppLockPasscodeCoverState,
    evaluating: Boolean,
    actions: @Composable () -> Unit,
) {
    ProtectDialogInput { snackbar ->
        Surface(
            modifier = Modifier.fillMaxSize().testTag("app.lock"),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                WhiteNoiseSnackbarHost(snackbar)
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .imePadding()
                            .whiteNoiseVerticalScroll()
                            .padding(horizontal = 24.dp, vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().widthIn(max = 400.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        PasscodeCoverHeader(state)
                        if (evaluating) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text(
                                    text = stringResource(R.string.app_unlock_checking),
                                    modifier = Modifier.testTag("app.lock.checking"),
                                )
                            }
                        } else {
                            actions()
                        }
                    }
                }
            }
        }
    }
}

/** Identifies the locked surface and explains when its credential store cannot be read. */
@Composable
private fun PasscodeCoverHeader(state: AppLockPasscodeCoverState) {
    Icon(
        painter = painterResource(R.drawable.ic_lock),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(48.dp),
    )
    Text(
        text = stringResource(R.string.app_locked_title),
        style = MaterialTheme.typography.headlineSmall,
        textAlign = TextAlign.Center,
    )
    Text(
        text =
            stringResource(
                when {
                    state.restartRequired -> R.string.app_lock_passcode_restart_required
                    state.storageUnavailable -> R.string.app_lock_passcode_storage_unavailable
                    else -> R.string.app_lock_passcode_locked_body
                },
            ),
        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
}

/** Shows current verification feedback, storage retry, and the available unlock controls. */
@Composable
private fun AppLockPasscodeInputSection(
    state: AppLockPasscodeCoverState,
    input: TextFieldState,
    onSubmit: () -> Unit,
    onUseBiometrics: () -> Unit,
    onRetryStorage: () -> Unit,
) {
    if (state.restartRequired) return
    if (!state.storageUnavailable) {
        PasscodeSecureInputField(
            state = input,
            kind = state.kind,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.passcode.input"),
            enabled = state.inputEnabled,
            onKeyboardAction = { onSubmit() },
        )
    }
    PasscodeVerificationStatus(state.verifying, state.lockoutRemainingMillis, state.lockoutAnnouncement) { countdown ->
        Text(
            text = countdown,
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.lockout"),
        )
    }
    if (state.biometricInvalidated && !state.storageUnavailable) {
        WhiteNoiseCallout(
            text = stringResource(R.string.app_lock_biometric_invalidated),
            icon = R.drawable.ic_warning,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.biometric_invalidated"),
        )
    }
    state.error?.takeIf { state.lockoutRemainingMillis == 0L }?.let {
        Text(
            text = it.resolve(LocalContext.current),
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .testTag("app.lock.error")
                    .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (state.storageUnavailable) {
        WhiteNoiseButton(
            onClick = onRetryStorage,
            modifier = Modifier.fillMaxWidth().testTag("app.unlock"),
        ) { Text(stringResource(R.string.retry)) }
    } else {
        WhiteNoiseButton(
            onClick = onSubmit,
            enabled = input.text.isNotEmpty() && state.inputEnabled,
            modifier = Modifier.fillMaxWidth().testTag("app.unlock"),
        ) { Text(stringResource(R.string.app_unlock)) }
        if (state.canOfferBiometrics) {
            WhiteNoiseOutlinedButton(
                onClick = onUseBiometrics,
                enabled = !state.verifying,
                modifier = Modifier.fillMaxWidth().testTag("app.lock.biometric"),
            ) { Text(stringResource(R.string.app_lock_use_biometrics)) }
        }
    }
}

private enum class ForgotPasscodeStep {
    None,
    Explain,
    Confirm,
    Clearing,
    Retry,
    ClearFailed,
}

/** Routes local recovery between the warning, typed confirmation, and Android settings fallback. */
@Composable
private fun ForgotPasscodeLocalEraseDialogs(
    step: ForgotPasscodeStep,
    keywordInput: TextFieldState,
    onStepChange: (ForgotPasscodeStep) -> Unit,
    onConfirmErase: suspend () -> DeviceEraseResult,
    onOpenAppSettings: () -> Unit,
) {
    val secureProperties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false)
    val dismiss = { onStepChange(ForgotPasscodeStep.None) }
    val confirm = { onStepChange(ForgotPasscodeStep.Clearing) }
    val cancel: @Composable () -> Unit = {
        TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
    }
    // A lost window requires fresh consent. Never queue a retry or treat coroutine cancellation as refusal.
    if (step == ForgotPasscodeStep.Clearing) {
        LaunchedEffect(Unit) {
            val result = runCatchingException { onConfirmErase() }.getOrDefault(DeviceEraseResult.Refused)
            onStepChange(
                when (result) {
                    DeviceEraseResult.Requested -> ForgotPasscodeStep.None
                    DeviceEraseResult.Refused -> ForgotPasscodeStep.ClearFailed
                    DeviceEraseResult.AwaitingWindow -> ForgotPasscodeStep.Retry
                },
            )
        }
    }
    when (step) {
        ForgotPasscodeStep.None -> Unit
        ForgotPasscodeStep.Explain ->
            WhiteNoiseAlertDialog(
                onDismissRequest = dismiss,
                properties = secureProperties,
                modifier = Modifier.systemBarsPadding().imePadding(),
                title = { ProtectedDialogTitle { Text(stringResource(R.string.app_lock_forgot_title)) } },
                text = { ForgotPasscodeWarning() },
                dismissButton = { cancel() },
                confirmButton = {
                    TextButton(
                        onClick = { onStepChange(ForgotPasscodeStep.Confirm) },
                        modifier = Modifier.testTag("app.lock.forgot.continue"),
                    ) {
                        Text(stringResource(R.string.erase_all_app_data), color = MaterialTheme.colorScheme.error)
                    }
                },
            )
        ForgotPasscodeStep.Confirm,
        ForgotPasscodeStep.Clearing,
        ForgotPasscodeStep.Retry,
        -> ForgotPasscodeErasePrompt(step, keywordInput, secureProperties, dismiss, confirm)
        ForgotPasscodeStep.ClearFailed ->
            WhiteNoiseAlertDialog(
                onDismissRequest = dismiss,
                properties = secureProperties,
                title = { Text(stringResource(R.string.app_lock_forgot_clear_failed_title)) },
                text = { Text(stringResource(R.string.app_lock_forgot_clear_failed_body)) },
                dismissButton = { cancel() },
                confirmButton = {
                    WhiteNoiseButton(onClick = onOpenAppSettings) {
                        Text(stringResource(R.string.app_lock_open_app_settings))
                    }
                },
            )
    }
}

/** Keep the same secure dialog focused while Android checks the clipboard and prevent repeat submissions. */
@Composable
private fun ForgotPasscodeErasePrompt(
    step: ForgotPasscodeStep,
    keywordInput: TextFieldState,
    secureProperties: DialogProperties,
    dismiss: () -> Unit,
    onConfirmErase: () -> Unit,
) {
    val clearing = step == ForgotPasscodeStep.Clearing
    val keyword = stringResource(R.string.erase_all_app_data_confirm_keyword)
    val confirmed =
        keywordInput.text
            .toString()
            .trim()
            .equals(keyword, ignoreCase = true)
    WhiteNoiseAlertDialog(
        onDismissRequest = dismiss,
        dismissEnabled = { !clearing },
        properties = secureProperties,
        modifier = Modifier.systemBarsPadding().imePadding(),
        title = { ProtectedDialogTitle { Text(stringResource(R.string.app_lock_forgot_confirm_title)) } },
        text = {
            if (clearing) {
                CircularProgressIndicator()
            } else {
                ForgotPasscodeConfirmation(keyword, keywordInput, retry = step == ForgotPasscodeStep.Retry)
            }
        },
        dismissButton = { if (!clearing) TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = { if (!clearing) ConfirmLocalEraseButton(confirmed, onConfirmErase) },
    )
}

/** Explains which local data will be lost before offering the separate confirmation. */
@Composable
private fun ForgotPasscodeWarning() {
    Column(
        modifier = Modifier.fillMaxWidth().whiteNoiseVerticalScroll(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.app_lock_forgot_body), style = MaterialTheme.typography.bodyMedium)
        WhiteNoiseCallout(
            text = stringResource(R.string.app_lock_forgot_recovery_note),
            icon = R.drawable.ic_warning,
        )
    }
}

/** Prompts for the exact confirmation keyword before the local data-clear request. */
@Composable
private fun ForgotPasscodeConfirmation(
    keyword: String,
    keywordInput: TextFieldState,
    retry: Boolean,
) {
    Column(
        modifier = Modifier.fillMaxWidth().whiteNoiseVerticalScroll(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = stringResource(R.string.app_lock_forgot_confirm_body, keyword),
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        )
        if (retry) {
            Text(stringResource(R.string.app_lock_forgot_clear_failed_title), color = MaterialTheme.colorScheme.error)
        }
        WhiteNoiseTextField(
            state = keywordInput,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.forgot.keyword"),
            placeholder = { Text(keyword) },
        )
    }
}

/** Enables the irreversible action only after the user enters the displayed confirmation keyword. */
@Composable
private fun ConfirmLocalEraseButton(
    confirmed: Boolean,
    onConfirmErase: () -> Unit,
) {
    TextButton(
        onClick = onConfirmErase,
        enabled = confirmed,
        modifier = Modifier.testTag("app.lock.forgot.confirm"),
    ) {
        Text(
            text = stringResource(R.string.erase),
            color =
                if (confirmed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                },
        )
    }
}

/** Opens this installation’s settings if Android declined the data-clear request. */
private fun openAppDetailsSettings(context: Context) {
    val intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    runCatching { context.startActivity(intent) }
}
