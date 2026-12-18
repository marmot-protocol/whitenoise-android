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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.clearAndroidAppData
import dev.ipf.whitenoise.android.state.formatPasscodeLockoutDuration
import dev.ipf.whitenoise.android.state.isStrongBiometricAvailable
import dev.ipf.whitenoise.android.state.requestBiometricShortcutUnlock
import dev.ipf.whitenoise.android.state.submitPasscodeUnlock
import kotlinx.coroutines.launch

/** Renderable snapshot of passcode-mode [AppLockScreen] state, decoupled for UI and screenshot tests. */
internal data class AppLockPasscodeCoverState(
    val kind: AppLockPasscodeKind = AppLockPasscodeKind.Pin,
    val verifying: Boolean = false,
    val storageUnavailable: Boolean = false,
    val biometricInvalidated: Boolean = false,
    val canOfferBiometrics: Boolean = false,
    val lockoutRemainingMillis: Long = 0L,
    val lockoutAnnouncement: String? = null,
    val error: AppText? = null,
)

/** Live controller adapter that feeds [AppLockPasscodeCover] from [AppLockController]. */
@Composable
internal fun AppLockPasscodeLiveCover(
    appLock: AppLockController,
    evaluating: Boolean,
    error: AppText?,
    onLocalDeviceErase: (Context) -> Boolean = ::clearAndroidAppData,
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
        onConfirmLocalErase = { onLocalDeviceErase(context) },
    )
}

/**
 * Opaque, secure White Noise passcode lock screen.
 *
 * Keeps the protected shell uncomposed, protects input with [WindowSecureFlag], avoids live-region countdown
 * chatter, and bounds forgotten-passcode recovery strictly to local device-data clearing.
 */
@Suppress("LongMethod", "LongParameterList")
@Composable
internal fun AppLockPasscodeCover(
    state: AppLockPasscodeCoverState,
    evaluating: Boolean = false,
    onSubmitPasscode: (String) -> Unit,
    onUseBiometrics: () -> Unit = {},
    onRetryStorage: () -> Unit = {},
    onConfirmLocalErase: () -> Boolean = { false },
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
        if (candidate.isNotEmpty() && !state.verifying && state.lockoutRemainingMillis == 0L && !state.storageUnavailable) {
            input.clearSecretText()
            onSubmitPasscode(candidate)
        }
    }

    ProtectDialogInput { snackbar ->
        Surface(
            modifier = Modifier.fillMaxSize().testTag("app.lock"),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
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
                                if (state.storageUnavailable) {
                                    R.string.app_lock_passcode_storage_unavailable
                                } else {
                                    R.string.app_lock_passcode_locked_body
                                },
                            ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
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
                        AppLockPasscodeInputSection(
                            state = state,
                            input = input,
                            context = context,
                            onSubmit = submit,
                            onUseBiometrics = onUseBiometrics,
                            onRetryStorage = onRetryStorage,
                        )
                        TextButton(
                            onClick = { forgotStep = ForgotPasscodeStep.Explain },
                            enabled = !state.verifying,
                            modifier = Modifier.testTag("app.lock.forgot"),
                        ) { Text(stringResource(R.string.app_lock_forgot_passcode)) }
                    }
                }
                WhiteNoiseSnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }

    ForgotPasscodeLocalEraseDialogs(
        step = forgotStep,
        keywordInput = eraseKeywordInput,
        onStepChange = { next ->
            if (next == ForgotPasscodeStep.None) eraseKeywordInput.clearSecretText()
            forgotStep = next
        },
        onConfirmErase = {
            eraseKeywordInput.clearSecretText()
            val cleared = runCatching(onConfirmLocalErase).getOrDefault(false)
            forgotStep = if (cleared) ForgotPasscodeStep.None else ForgotPasscodeStep.ClearFailed
        },
        onOpenAppSettings = { openAppDetailsSettings(context) },
    )
}

@Suppress("LongParameterList", "LongMethod")
@Composable
private fun AppLockPasscodeInputSection(
    state: AppLockPasscodeCoverState,
    input: TextFieldState,
    context: Context,
    onSubmit: () -> Unit,
    onUseBiometrics: () -> Unit,
    onRetryStorage: () -> Unit,
) {
    if (!state.storageUnavailable) {
        PasscodeSecureInputField(
            state = input,
            kind = state.kind,
            label =
                stringResource(
                    if (state.kind == AppLockPasscodeKind.Pin) {
                        R.string.app_lock_pin_field_label
                    } else {
                        R.string.app_lock_passphrase_field_label
                    },
                ),
            modifier = Modifier.fillMaxWidth().testTag("app.lock.passcode.input"),
            enabled = !state.verifying && state.lockoutRemainingMillis == 0L,
            onKeyboardAction = { onSubmit() },
        )
    }
    if (state.verifying) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(stringResource(R.string.app_lock_passcode_checking), style = MaterialTheme.typography.bodySmall)
        }
    }
    if (state.lockoutRemainingMillis > 0L) {
        Text(
            text =
                stringResource(
                    R.string.app_lock_passcode_lockout_wait,
                    formatPasscodeLockoutDuration(state.lockoutRemainingMillis),
                ),
            color = MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.lockout"),
        )
    }
    state.lockoutAnnouncement?.let { announced ->
        Text(
            text = "",
            modifier =
                Modifier.size(0.dp).semantics {
                    contentDescription = announced
                    liveRegion = LiveRegionMode.Polite
                },
        )
    }
    if (state.biometricInvalidated && !state.storageUnavailable) {
        WhiteNoiseCallout(
            text = stringResource(R.string.app_lock_biometric_invalidated),
            icon = R.drawable.ic_warning,
            modifier = Modifier.fillMaxWidth().testTag("app.lock.biometric_invalidated"),
        )
    }
    if (state.lockoutRemainingMillis == 0L) {
        state.error?.let {
            Text(
                text = it.resolve(context),
                color = MaterialTheme.colorScheme.error,
                textAlign = TextAlign.Center,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .testTag("app.lock.error")
                        .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    if (state.storageUnavailable) {
        WhiteNoiseButton(
            onClick = onRetryStorage,
            modifier = Modifier.fillMaxWidth().testTag("app.unlock"),
        ) { Text(stringResource(R.string.retry)) }
    } else {
        WhiteNoiseButton(
            onClick = onSubmit,
            enabled = input.text.isNotEmpty() && !state.verifying && state.lockoutRemainingMillis == 0L,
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
    ClearFailed,
}

@Suppress("LongMethod")
@Composable
private fun ForgotPasscodeLocalEraseDialogs(
    step: ForgotPasscodeStep,
    keywordInput: TextFieldState,
    onStepChange: (ForgotPasscodeStep) -> Unit,
    onConfirmErase: () -> Unit,
    onOpenAppSettings: () -> Unit,
) {
    val secureProperties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false)
    when (step) {
        ForgotPasscodeStep.None -> Unit
        ForgotPasscodeStep.Explain -> {
            WhiteNoiseAlertDialog(
                onDismissRequest = { onStepChange(ForgotPasscodeStep.None) },
                properties = secureProperties,
                modifier = Modifier.systemBarsPadding().imePadding(),
                title = { ProtectedDialogTitle { Text(stringResource(R.string.app_lock_forgot_title)) } },
                text = {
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
                },
                dismissButton = {
                    TextButton(onClick = { onStepChange(ForgotPasscodeStep.None) }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            keywordInput.clearSecretText()
                            onStepChange(ForgotPasscodeStep.Confirm)
                        },
                        modifier = Modifier.testTag("app.lock.forgot.continue"),
                    ) {
                        Text(
                            text = stringResource(R.string.erase_all_app_data),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
            )
        }
        ForgotPasscodeStep.Confirm -> {
            val keyword = stringResource(R.string.erase_all_app_data_confirm_keyword)
            val confirmed =
                keywordInput.text
                    .toString()
                    .trim()
                    .equals(keyword, ignoreCase = true)
            WhiteNoiseAlertDialog(
                onDismissRequest = { onStepChange(ForgotPasscodeStep.None) },
                properties = secureProperties,
                modifier = Modifier.systemBarsPadding().imePadding(),
                title = { ProtectedDialogTitle { Text(stringResource(R.string.app_lock_forgot_confirm_title)) } },
                text = {
                    Column(
                        modifier = Modifier.fillMaxWidth().whiteNoiseVerticalScroll(),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.app_lock_forgot_confirm_body, keyword),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        WhiteNoiseTextField(
                            state = keywordInput,
                            modifier = Modifier.fillMaxWidth().testTag("app.lock.forgot.keyword"),
                            placeholder = { Text(keyword) },
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { onStepChange(ForgotPasscodeStep.None) }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
                confirmButton = {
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
                },
            )
        }
        ForgotPasscodeStep.ClearFailed -> {
            WhiteNoiseAlertDialog(
                onDismissRequest = { onStepChange(ForgotPasscodeStep.None) },
                properties = secureProperties,
                title = { Text(stringResource(R.string.app_lock_forgot_clear_failed_title)) },
                text = { Text(stringResource(R.string.app_lock_forgot_clear_failed_body)) },
                dismissButton = {
                    TextButton(onClick = { onStepChange(ForgotPasscodeStep.None) }) {
                        Text(stringResource(R.string.cancel))
                    }
                },
                confirmButton = {
                    WhiteNoiseButton(onClick = onOpenAppSettings) {
                        Text(stringResource(R.string.app_lock_open_app_settings))
                    }
                },
            )
        }
    }
}

private fun openAppDetailsSettings(context: Context) {
    val intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    runCatching { context.startActivity(intent) }
}
