@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.content.Context
import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.text.input.TextFieldState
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.PasscodeVerifyOutcome
import dev.ipf.whitenoise.android.state.isStrongBiometricAvailable
import dev.ipf.whitenoise.android.ui.findActivity
import kotlinx.coroutines.CoroutineScope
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

    /** Starts one request bound to this credential and foreground session. */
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

    /** Dismisses the pending action once, without authorizing it. */
    fun cancel() {
        val current = active ?: return
        active = null
        current.onDismiss()
    }

    /** Delivers success only to the same action, foreground session, and configured credential. */
    internal fun complete(request: PasscodeChallengeRequest) {
        if (active !== request) return
        active = null
        val sameSession =
            appLock.foregroundAccessGeneration == request.foregroundGeneration &&
                appLock.passcode.credentialGeneration.get() == request.generation
        if (appLock.usesPasscodeCover && appLock.foregroundWorkAllowed && sameSession) {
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

/** Holds transient input and a single cancellable framework prompt for the active dialog. */
private class PasscodeChallengeInput {
    val input = TextFieldState()
    var errorMessage by mutableStateOf<String?>(null)
        private set
    private var biometricSignal: CancellationSignal? = null

    /** Discards unsubmitted text and stops any outstanding biometric request. */
    fun clear() {
        biometricSignal?.cancel()
        biometricSignal = null
        input.clearSecretText()
    }

    /** Verifies the typed credential and ignores completion after the configured passcode changes. */
    fun submit(
        context: Context,
        appLock: AppLockController,
        scope: CoroutineScope,
        onVerified: () -> Unit,
    ) {
        val candidate = input.text.toString()
        if (candidate.isEmpty()) return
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

    /** A revoked enrollment disables the shortcut while keeping typed entry available for this action. */
    fun launchBiometrics(
        context: Context,
        appLock: AppLockController,
        scope: CoroutineScope,
        @StringRes titleRes: Int,
        onVerified: () -> Unit,
    ) {
        val host = context.findActivity() ?: return
        val generation = appLock.passcode.credentialGeneration.get()
        biometricSignal?.cancel()
        biometricSignal =
            launchPasscodeBiometricFrameworkPrompt(
                host = host,
                appLock = appLock,
                scope = scope,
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
                        appLock.passcode.handleBiometricInvalidated { errorMessage = it.resolve(context) }
                    }
                    PasscodeBiometricFrameworkOutcome.Unavailable -> {
                        errorMessage = context.getString(R.string.app_lock_auth_unavailable)
                    }
                    PasscodeBiometricFrameworkOutcome.Cancelled -> Unit
                }
            }
    }
}

/** Verifies one protected action with the shared lockout policy, independently of the global lock cover. */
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
    val entry = remember { PasscodeChallengeInput() }
    val lockout = rememberPasscodeLockoutDisplay(appLock)
    val strongBioAvailable = remember(context) { isStrongBiometricAvailable(context) }
    val canOfferBiometrics =
        allowBiometricShortcut &&
            appLock.passcode.canOfferBiometricShortcut(strongBioAvailable) &&
            lockout.remainingMillis == 0L
    val inputEnabled =
        !appLock.passcode.verifying && lockout.remainingMillis == 0L && !appLock.passcode.storageUnavailable
    val dismiss: () -> Unit = {
        entry.clear()
        onDismiss()
    }
    LaunchedEffect(appLock) {
        if (appLock.usesPasscodeCover) appLock.passcode.refreshStatus()
    }
    DisposableEffect(Unit) { onDispose(entry::clear) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { dismiss() }

    val submit: () -> Unit = {
        if (inputEnabled) entry.submit(context, appLock, scope, onVerified)
    }
    val launchBiometrics: () -> Unit = {
        if (canOfferBiometrics && !appLock.passcode.verifying) {
            entry.launchBiometrics(context, appLock, scope, titleRes, onVerified)
        }
    }
    WhiteNoiseAlertDialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, decorFitsSystemWindows = false),
        modifier = Modifier.systemBarsPadding().imePadding(),
        text = {
            ProtectDialogInput { snackbar ->
                Column {
                    WhiteNoiseSnackbarHost(snackbar)
                    PasscodeChallengeDialogBody(
                        title = stringResource(titleRes),
                        entry = entry,
                        appLock = appLock,
                        lockout = lockout,
                        onSubmit = submit,
                        onLaunchBiometrics = launchBiometrics.takeIf { canOfferBiometrics },
                    )
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            WhiteNoiseButton(
                onClick = submit,
                enabled = entry.input.text.isNotEmpty() && inputEnabled,
                modifier = Modifier.testTag("passcode.challenge.confirm"),
            ) { Text(stringResource(R.string.app_lock_passcode_continue)) }
        },
    )
}

/** Displays authentication feedback and the permitted credential controls for a single action. */
@Suppress("LongParameterList")
@Composable
private fun PasscodeChallengeDialogBody(
    title: String,
    entry: PasscodeChallengeInput,
    appLock: AppLockController,
    lockout: PasscodeLockoutDisplay,
    onSubmit: () -> Unit,
    onLaunchBiometrics: (() -> Unit)?,
) {
    val storageUnavailable = appLock.passcode.storageUnavailable
    val verifying = appLock.passcode.verifying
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
            style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
        )
        if (!storageUnavailable) {
            PasscodeSecureInputField(
                state = entry.input,
                kind = appLock.passcode.kind,
                modifier = Modifier.fillMaxWidth().testTag("passcode.challenge.input"),
                enabled = !verifying && lockout.remainingMillis == 0L,
                errorMessage = entry.errorMessage.takeIf { lockout.remainingMillis == 0L },
                onKeyboardAction = { onSubmit() },
            )
        }
        PasscodeVerificationStatus(verifying, lockout.remainingMillis, lockout.announcement) { countdown ->
            Text(
                text = countdown,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                modifier = Modifier.testTag("passcode.challenge.lockout"),
            )
        }
        if (appLock.passcode.biometricInvalidated && !storageUnavailable) {
            Text(
                text = stringResource(R.string.app_lock_biometric_invalidated),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
            )
        }
        if (onLaunchBiometrics != null) {
            OutlinedButton(
                onClick = onLaunchBiometrics,
                enabled = !verifying,
                modifier = Modifier.fillMaxWidth().testTag("passcode.challenge.biometric"),
            ) { Text(stringResource(R.string.app_lock_use_biometrics)) }
        }
    }
}
