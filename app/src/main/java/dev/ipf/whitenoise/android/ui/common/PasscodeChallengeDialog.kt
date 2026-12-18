@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.PasscodeVerifyOutcome
import dev.ipf.whitenoise.android.state.formatPasscodeLockoutDuration
import dev.ipf.whitenoise.android.state.isStrongBiometricAvailable
import dev.ipf.whitenoise.android.ui.findActivity
import kotlinx.coroutines.launch

/** One pending passcode verification request bound to a single sensitive action. */
internal class PasscodeChallengeRequest(
    @param:StringRes val titleRes: Int,
    val allowBiometricShortcut: Boolean,
    val generation: Long,
    val foregroundGeneration: Long,
    val onVerified: () -> Unit,
    val onDismiss: () -> Unit = {},
)

/** Hosts at most one active [PasscodeChallengeDialog] and cancels it cleanly on stop, dispose, or mode change. */
internal class PasscodeChallengeHostState(
    private val appLock: AppLockController,
) {
    var active by mutableStateOf<PasscodeChallengeRequest?>(null)
        private set

    fun request(
        @StringRes titleRes: Int,
        allowBiometricShortcut: Boolean,
        onDismiss: () -> Unit = {},
        onVerified: () -> Unit,
    ) {
        if (active != null) return
        active =
            PasscodeChallengeRequest(
                titleRes = titleRes,
                allowBiometricShortcut = allowBiometricShortcut,
                generation = appLock.passcode.credentialGeneration.get(),
                foregroundGeneration = appLock.foregroundAccessGeneration,
                onVerified = onVerified,
                onDismiss = onDismiss,
            )
    }

    fun cancel() {
        val current = active ?: return
        active = null
        current.onDismiss()
    }

    internal fun complete(request: PasscodeChallengeRequest) {
        if (active !== request) return
        active = null
        if (appLock.usesPasscodeCover &&
            appLock.foregroundWorkAllowed &&
            appLock.foregroundAccessGeneration == request.foregroundGeneration &&
            appLock.passcode.credentialGeneration.get() == request.generation
        ) {
            request.onVerified()
        } else {
            request.onDismiss()
        }
    }
}

/**
 * Remembers and mounts a [PasscodeChallengeHostState] that cancels automatically on `ON_STOP`, disposal,
 * App Lock cover engagement, or passcode method/credential changes.
 */
@Composable
internal fun rememberPasscodeChallengeHost(appLock: AppLockController): PasscodeChallengeHostState {
    val host = remember(appLock) { PasscodeChallengeHostState(appLock) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(host) { onDispose(host::cancel) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { host.cancel() }
    LaunchedEffect(appLock.method, appLock.screenVisible) {
        if (!appLock.usesPasscodeCover || appLock.screenVisible) host.cancel()
    }
    val request = host.active
    if (request != null) {
        PasscodeChallengeDialog(
            titleRes = request.titleRes,
            appLock = appLock,
            allowBiometricShortcut = request.allowBiometricShortcut,
            onDismiss = host::cancel,
            onVerified = {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    host.complete(request)
                } else {
                    host.cancel()
                }
            },
        )
    }
    return host
}

/**
 * Modal secure dialog verifying the user's White Noise passcode (or optional `BIOMETRIC_STRONG`-only shortcut)
 * for one sensitive action. Shares the durable lockout throttle and never unlocks the global app cover.
 */
@Suppress("LongMethod")
@Composable
internal fun PasscodeChallengeDialog(
    @StringRes titleRes: Int,
    appLock: AppLockController,
    allowBiometricShortcut: Boolean,
    onDismiss: () -> Unit,
    onVerified: () -> Unit,
) {
    WindowSecureFlag()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val input = remember { TextFieldState() }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var biometricSignal by remember { mutableStateOf<CancellationSignal?>(null) }
    val lockout = rememberPasscodeLockoutDisplay(appLock)
    val strongBioAvailable = remember(context) { isStrongBiometricAvailable(context) }
    val canOfferBiometrics =
        allowBiometricShortcut &&
            appLock.passcode.canOfferBiometricShortcut(strongBioAvailable) &&
            lockout.remainingMillis == 0L
    val verifying = appLock.passcode.verifying
    val storageUnavailable = appLock.passcode.storageUnavailable
    val kind = appLock.passcode.kind

    LaunchedEffect(appLock) {
        if (appLock.usesPasscodeCover) appLock.passcode.refreshStatus()
    }
    DisposableEffect(Unit) {
        onDispose {
            biometricSignal?.cancel()
            biometricSignal = null
            input.clearSecretText()
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        biometricSignal?.cancel()
        biometricSignal = null
        input.clearSecretText()
        onDismiss()
    }

    val submit: () -> Unit = {
        val candidate = input.text.toString()
        if (candidate.isNotEmpty() && !verifying && lockout.remainingMillis == 0L && !storageUnavailable) {
            input.clearSecretText()
            errorMessage = null
            val generation = appLock.passcode.credentialGeneration.get()
            scope.launch {
                val outcome = appLock.passcode.verifyPasscode(candidate)
                if (appLock.passcode.credentialGeneration.get() != generation) return@launch
                when (outcome) {
                    PasscodeVerifyOutcome.Verified -> onVerified()
                    is PasscodeVerifyOutcome.Incorrect -> {
                        if (outcome.lockoutRemainingMillis == 0L) {
                            errorMessage = context.getString(R.string.app_lock_passcode_incorrect)
                        }
                    }
                    is PasscodeVerifyOutcome.LockedOut -> Unit
                    PasscodeVerifyOutcome.StorageUnavailable,
                    PasscodeVerifyOutcome.NotConfigured,
                    -> errorMessage = context.getString(R.string.app_lock_passcode_storage_unavailable)
                }
            }
        }
    }

    val launchBiometrics: () -> Unit = {
        val host = context.findActivity()
        if (host != null && canOfferBiometrics && !verifying) {
            val generation = appLock.passcode.credentialGeneration.get()
            biometricSignal?.cancel()
            biometricSignal =
                launchPasscodeBiometricFrameworkPrompt(
                    host = host,
                    title = titleRes,
                    subtitle = R.string.app_lock_biometric_prompt_subtitle,
                    negativeLabel = R.string.app_lock_use_passcode,
                    enrollNewKey = false,
                ) { outcome ->
                    biometricSignal = null
                    when (outcome) {
                        PasscodeBiometricFrameworkOutcome.Verified -> {
                            scope.launch {
                                if (appLock.passcode.permitsBiometricSuccess(generation)) {
                                    input.clearSecretText()
                                    onVerified()
                                }
                            }
                        }
                        PasscodeBiometricFrameworkOutcome.InvalidatedByEnrollment -> {
                            appLock.passcode.handleBiometricInvalidated {
                                errorMessage = it.resolve(context)
                            }
                        }
                        PasscodeBiometricFrameworkOutcome.Unavailable -> {
                            errorMessage = context.getString(R.string.app_lock_auth_unavailable)
                        }
                        PasscodeBiometricFrameworkOutcome.Cancelled -> Unit
                    }
                }
        }
    }

    WhiteNoiseAlertDialog(
        onDismissRequest = {
            biometricSignal?.cancel()
            input.clearSecretText()
            onDismiss()
        },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false),
        modifier = Modifier.systemBarsPadding().imePadding(),
        text = {
            ProtectDialogInput { snackbar ->
                Column {
                    WhiteNoiseSnackbarHost(snackbar)
                    PasscodeChallengeDialogBody(
                        title = stringResource(titleRes),
                        input = input,
                        kind = kind,
                        verifying = verifying,
                        storageUnavailable = storageUnavailable,
                        lockout = lockout,
                        errorMessage = errorMessage,
                        biometricInvalidated = appLock.passcode.biometricInvalidated,
                        canOfferBiometrics = canOfferBiometrics,
                        onSubmit = submit,
                        onLaunchBiometrics = launchBiometrics,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    biometricSignal?.cancel()
                    input.clearSecretText()
                    onDismiss()
                },
            ) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            WhiteNoiseButton(
                onClick = submit,
                enabled =
                    input.text.isNotEmpty() &&
                        !verifying &&
                        lockout.remainingMillis == 0L &&
                        !storageUnavailable,
                modifier = Modifier.testTag("passcode.challenge.confirm"),
            ) { Text(stringResource(R.string.app_lock_passcode_continue)) }
        },
    )
}

@Suppress("LongParameterList")
@Composable
private fun PasscodeChallengeDialogBody(
    title: String,
    input: TextFieldState,
    kind: AppLockPasscodeKind,
    verifying: Boolean,
    storageUnavailable: Boolean,
    lockout: PasscodeLockoutDisplay,
    errorMessage: String?,
    biometricInvalidated: Boolean,
    canOfferBiometrics: Boolean,
    onSubmit: () -> Unit,
    onLaunchBiometrics: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().whiteNoiseVerticalScroll().testTag("passcode.challenge.dialog"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text =
                stringResource(
                    if (storageUnavailable) {
                        R.string.app_lock_passcode_storage_unavailable
                    } else {
                        R.string.app_lock_passcode_challenge_subtitle
                    },
                ),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (!storageUnavailable) {
            PasscodeSecureInputField(
                state = input,
                kind = kind,
                label =
                    stringResource(
                        if (kind == AppLockPasscodeKind.Pin) {
                            R.string.app_lock_pin_field_label
                        } else {
                            R.string.app_lock_passphrase_field_label
                        },
                    ),
                modifier = Modifier.fillMaxWidth().testTag("passcode.challenge.input"),
                enabled = !verifying && lockout.remainingMillis == 0L,
                errorMessage = errorMessage.takeIf { lockout.remainingMillis == 0L },
                onKeyboardAction = { onSubmit() },
            )
        }
        if (verifying) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(stringResource(R.string.app_lock_passcode_checking), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (lockout.remainingMillis > 0L) {
            Text(
                text =
                    stringResource(
                        R.string.app_lock_passcode_lockout_wait,
                        formatPasscodeLockoutDuration(lockout.remainingMillis),
                    ),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("passcode.challenge.lockout"),
            )
        }
        lockout.announcement?.let { announced ->
            Text(
                text = "",
                modifier =
                    Modifier.size(0.dp).semantics {
                        contentDescription = announced
                        liveRegion = LiveRegionMode.Polite
                    },
            )
        }
        if (biometricInvalidated && !storageUnavailable) {
            Text(
                text = stringResource(R.string.app_lock_biometric_invalidated),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (canOfferBiometrics) {
            OutlinedButton(
                onClick = onLaunchBiometrics,
                enabled = !verifying,
                modifier = Modifier.fillMaxWidth().testTag("passcode.challenge.biometric"),
            ) { Text(stringResource(R.string.app_lock_use_biometrics)) }
        }
    }
}
