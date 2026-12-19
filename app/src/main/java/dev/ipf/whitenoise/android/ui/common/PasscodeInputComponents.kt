@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.PasscodeBiometricCipherResult
import dev.ipf.whitenoise.android.PasscodeBiometricCryptoGate
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.formatPasscodeLockoutDuration
import dev.ipf.whitenoise.android.ui.IncognitoKeyboardScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.crypto.Cipher

/**
 * Shared passcode text field with incognito IME hinting, keyboard type matching [kind], and an
 * accessible visibility toggle. Callers must clear [state] via [clearSecretText] on submit, stop, and dispose.
 */
@Suppress("LongParameterList")
@Composable
internal fun PasscodeSecureInputField(
    state: TextFieldState,
    kind: AppLockPasscodeKind,
    label: String =
        stringResource(
            if (kind == AppLockPasscodeKind.Pin) {
                R.string.app_lock_pin_field_label
            } else {
                R.string.app_lock_passphrase_field_label
            },
        ),
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    errorMessage: String? = null,
    imeAction: ImeAction = ImeAction.Done,
    onKeyboardAction: KeyboardActionHandler? = null,
) {
    var visible by remember(kind) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { visible = false }
    val keyboardType =
        if (kind == AppLockPasscodeKind.Pin) KeyboardType.NumberPassword else KeyboardType.Password
    IncognitoKeyboardScope(enabled = true) {
        WhiteNoiseSecureTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            label = { Text(label) },
            errorMessage = errorMessage,
            textObfuscationMode = if (visible) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
            keyboardOptions =
                KeyboardOptions(
                    keyboardType = keyboardType,
                    autoCorrectEnabled = false,
                    imeAction = imeAction,
                ),
            onKeyboardAction = onKeyboardAction,
            trailingIcon = {
                IconButton(onClick = { visible = !visible }, enabled = enabled) {
                    Icon(
                        painter =
                            painterResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                        contentDescription =
                            stringResource(
                                if (visible) R.string.app_lock_hide_passcode else R.string.app_lock_show_passcode,
                            ),
                    )
                }
            },
        )
    }
}

/** Renderable snapshot of passcode-mode [AppLockScreen] state, decoupled for UI and screenshot tests. */
internal data class AppLockPasscodeCoverState(
    val kind: AppLockPasscodeKind = AppLockPasscodeKind.Pin,
    val verifying: Boolean = false,
    val storageUnavailable: Boolean = false,
    val restartRequired: Boolean = false,
    val biometricInvalidated: Boolean = false,
    val canOfferBiometrics: Boolean = false,
    val lockoutRemainingMillis: Long = 0L,
    val lockoutAnnouncement: String? = null,
    val error: AppText? = null,
) {
    val inputEnabled: Boolean
        get() = !verifying && lockoutRemainingMillis == 0L && !storageUnavailable && !restartRequired
}

/** Shows verification progress and the countdown, announcing only the start and end of the wait. */
@Composable
internal fun PasscodeVerificationStatus(
    verifying: Boolean,
    remainingMillis: Long,
    announcement: String?,
    countdown: @Composable (String) -> Unit,
) {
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
    if (remainingMillis > 0L) {
        val duration = formatPasscodeLockoutDuration(remainingMillis)
        countdown(stringResource(R.string.app_lock_passcode_lockout_wait, duration))
    }
    announcement?.let { announced ->
        Text(
            text = "",
            modifier =
                Modifier.size(0.dp).semantics {
                    contentDescription = announced
                    liveRegion = LiveRegionMode.Polite
                },
        )
    }
}

/** Snapshot of a live lockout countdown plus a discrete accessibility announcement (never per tick). */
internal data class PasscodeLockoutDisplay(
    val remainingMillis: Long,
    val announcement: String?,
)

/**
 * Tracks live remaining lockout duration for [appLock] without reading storage on every tick.
 * Emits accessibility announcements only on lockout entry and completion (never per second).
 */
@Composable
internal fun rememberPasscodeLockoutDisplay(appLock: AppLockController): PasscodeLockoutDisplay {
    val context = LocalContext.current
    val baseRemaining = appLock.passcode.lockoutRemainingMillis
    val anchor = appLock.passcode.lockoutAnchorElapsedRealtime
    var liveRemaining by remember(baseRemaining, anchor) {
        mutableLongStateOf(appLock.passcode.currentLockoutRemainingMillis())
    }
    var announcement by remember { mutableStateOf<String?>(null) }
    var wasLockedOut by remember { mutableStateOf(liveRemaining > 0L) }

    LaunchedEffect(baseRemaining, anchor) {
        var current = appLock.passcode.currentLockoutRemainingMillis()
        liveRemaining = current
        if (current > 0L) {
            if (!wasLockedOut) {
                wasLockedOut = true
                announcement =
                    context.getString(
                        R.string.app_lock_passcode_lockout_announced,
                        formatPasscodeLockoutDuration(current),
                    )
            }
            while (current > 0L) {
                delay((current - 1L) % LOCKOUT_SECOND_MS + 1L)
                current = appLock.passcode.currentLockoutRemainingMillis()
                liveRemaining = current
            }
            if (wasLockedOut) {
                wasLockedOut = false
                announcement = context.getString(R.string.app_lock_passcode_lockout_ended)
            }
        } else if (wasLockedOut) {
            wasLockedOut = false
            announcement = context.getString(R.string.app_lock_passcode_lockout_ended)
        }
    }
    return PasscodeLockoutDisplay(liveRemaining, announcement)
}

/** Outcome of a framework `BIOMETRIC_STRONG`-only prompt for a sensitive action or shortcut enrollment. */
internal enum class PasscodeBiometricFrameworkOutcome {
    Verified,
    InvalidatedByEnrollment,
    Cancelled,
    Unavailable,
}

/** Starts a cancellable strong-biometric operation, including the time spent preparing its key. */
internal fun launchPasscodeBiometricFrameworkPrompt(
    host: Activity,
    appLock: AppLockController,
    scope: CoroutineScope,
    @StringRes title: Int,
    @StringRes subtitle: Int,
    @StringRes negativeLabel: Int,
    enrollNewKey: Boolean,
    onOutcome: (PasscodeBiometricFrameworkOutcome) -> Unit,
): CancellationSignal =
    PasscodeBiometricOperation(host, appLock, scope, onOutcome)
        .start(title, subtitle, negativeLabel, enrollNewKey)

/** Keeps prompt preparation, the Android callback and cipher completion under one cancellation signal. */
private class PasscodeBiometricOperation(
    private val host: Activity,
    private val appLock: AppLockController,
    private val scope: CoroutineScope,
    private val onOutcome: (PasscodeBiometricFrameworkOutcome) -> Unit,
) {
    private val gate = PasscodeBiometricCryptoGate()
    private val signal = CancellationSignal()
    private val generation = appLock.passcode.credentialGeneration.get()
    private val foreground = appLock.foregroundAccessGeneration

    /** Discard work from replaced prompts, credentials, activities or foreground sessions. */
    private fun current(): Boolean {
        val activeHost = !signal.isCanceled && !host.isFinishing && !host.isDestroyed
        val sameSession = foreground == appLock.foregroundAccessGeneration && appLock.foregroundWorkAllowed
        return activeHost && sameSession && generation == appLock.passcode.credentialGeneration.get()
    }

    /** Consume the signal before calling back, including on an immediate platform error. */
    private fun finish(result: PasscodeBiometricFrameworkOutcome) {
        if (!current()) return
        signal.cancel()
        onOutcome(result)
    }

    /** Wait for Keystore away from the UI thread, then present the prompt only to its original owner. */
    fun start(
        @StringRes title: Int,
        @StringRes subtitle: Int,
        @StringRes negativeLabel: Int,
        enrollNewKey: Boolean,
    ): CancellationSignal {
        scope.launch {
            if (!current()) return@launch
            val prepared = appLock.passcode.withBiometricKey { prepare(enrollNewKey) }
            if (!current()) return@launch
            when (prepared) {
                is PasscodeBiometricCipherResult.Ready ->
                    runCatching {
                        BiometricPrompt
                            .Builder(host)
                            .setTitle(host.getString(title))
                            .setSubtitle(host.getString(subtitle))
                            .setAllowedAuthenticators(APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS)
                            .setNegativeButton(host.getString(negativeLabel), host.mainExecutor) { _, _ ->
                                finish(PasscodeBiometricFrameworkOutcome.Cancelled)
                            }.build()
                            .authenticate(
                                BiometricPrompt.CryptoObject(prepared.cipher),
                                signal,
                                host.mainExecutor,
                                callback(prepared.cipher),
                            )
                    }.onFailure { finish(PasscodeBiometricFrameworkOutcome.Unavailable) }
                PasscodeBiometricCipherResult.InvalidatedByEnrollment,
                PasscodeBiometricCipherResult.NotEnrolled,
                -> finish(PasscodeBiometricFrameworkOutcome.InvalidatedByEnrollment)
                PasscodeBiometricCipherResult.Unavailable -> finish(PasscodeBiometricFrameworkOutcome.Unavailable)
            }
        }
        return signal
    }

    /** Only explicit enrollment may replace a key. */
    private fun prepare(enrollNewKey: Boolean): PasscodeBiometricCipherResult =
        if (enrollNewKey) {
            runCatching { PasscodeBiometricCipherResult.Ready(gate.enrollAndCreateCipher()) }
                .getOrElse { PasscodeBiometricCipherResult.Unavailable }
        } else {
            gate.createUnlockCipher()
        }

    /** Require the exact authorized cipher. Only an explicit dismissal should be silent. */
    private fun callback(cipher: Cipher) =
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                scope.launch {
                    if (!current()) return@launch
                    val verified = appLock.passcode.withBiometricKey { gate.verifyFramework(result, cipher) }
                    finish(
                        if (verified) {
                            PasscodeBiometricFrameworkOutcome.Verified
                        } else {
                            PasscodeBiometricFrameworkOutcome.Unavailable
                        },
                    )
                }
            }

            override fun onAuthenticationError(
                errorCode: Int,
                errString: CharSequence,
            ) {
                finish(passcodeBiometricErrorOutcome(errorCode))
            }
        }
}

/** A lockout or hardware failure needs visible feedback even if Android never opened a sheet. */
internal fun passcodeBiometricErrorOutcome(errorCode: Int): PasscodeBiometricFrameworkOutcome =
    when (errorCode) {
        BiometricPrompt.BIOMETRIC_ERROR_CANCELED,
        BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED,
        -> PasscodeBiometricFrameworkOutcome.Cancelled
        else -> PasscodeBiometricFrameworkOutcome.Unavailable
    }

private const val LOCKOUT_SECOND_MS = 1_000L
