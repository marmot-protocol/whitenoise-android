@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.common

import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import dev.ipf.whitenoise.android.PasscodeBiometricCipherResult
import dev.ipf.whitenoise.android.PasscodeBiometricCryptoGate
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
import dev.ipf.whitenoise.android.state.formatPasscodeLockoutDuration
import dev.ipf.whitenoise.android.ui.IncognitoKeyboardScope
import kotlinx.coroutines.delay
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
    label: String,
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
                        painter = painterResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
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
                delay(LOCKOUT_TICK_MS)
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

/**
 * Launches a framework `BIOMETRIC_STRONG`-only prompt bound to [PasscodeBiometricCryptoGate].
 * Never permits `DEVICE_CREDENTIAL`. Returns the [CancellationSignal] when launched, or null on immediate failure.
 */
internal fun launchPasscodeBiometricFrameworkPrompt(
    host: Activity,
    @StringRes title: Int,
    @StringRes subtitle: Int,
    @StringRes negativeLabel: Int,
    enrollNewKey: Boolean,
    gate: PasscodeBiometricCryptoGate = PasscodeBiometricCryptoGate(),
    onOutcome: (PasscodeBiometricFrameworkOutcome) -> Unit,
): CancellationSignal? {
    val cipher: Cipher =
        if (enrollNewKey) {
            runCatching { gate.enrollAndCreateCipher() }.getOrElse {
                onOutcome(PasscodeBiometricFrameworkOutcome.Unavailable)
                return null
            }
        } else {
            when (val prepared = gate.createUnlockCipher()) {
                is PasscodeBiometricCipherResult.Ready -> prepared.cipher
                PasscodeBiometricCipherResult.InvalidatedByEnrollment,
                PasscodeBiometricCipherResult.NotEnrolled,
                -> {
                    onOutcome(PasscodeBiometricFrameworkOutcome.InvalidatedByEnrollment)
                    return null
                }
                PasscodeBiometricCipherResult.Unavailable -> {
                    onOutcome(PasscodeBiometricFrameworkOutcome.Unavailable)
                    return null
                }
            }
        }
    val signal = CancellationSignal()
    runCatching {
        BiometricPrompt
            .Builder(host)
            .setTitle(host.getString(title))
            .setSubtitle(host.getString(subtitle))
            .setAllowedAuthenticators(APP_LOCK_PASSCODE_BIOMETRIC_AUTHENTICATORS)
            .setNegativeButton(host.getString(negativeLabel), host.mainExecutor) { _, _ ->
                if (!signal.isCanceled) {
                    signal.cancel()
                    onOutcome(PasscodeBiometricFrameworkOutcome.Cancelled)
                }
            }.build()
            .authenticate(
                BiometricPrompt.CryptoObject(cipher),
                signal,
                host.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        if (signal.isCanceled) return
                        val verified = gate.verifyFramework(result, cipher)
                        signal.cancel()
                        onOutcome(
                            if (verified) {
                                PasscodeBiometricFrameworkOutcome.Verified
                            } else {
                                PasscodeBiometricFrameworkOutcome.Cancelled
                            },
                        )
                    }

                    override fun onAuthenticationError(
                        errorCode: Int,
                        errString: CharSequence,
                    ) {
                        if (!signal.isCanceled) {
                            signal.cancel()
                            onOutcome(PasscodeBiometricFrameworkOutcome.Cancelled)
                        }
                    }
                },
            )
    }.onFailure {
        signal.cancel()
        onOutcome(PasscodeBiometricFrameworkOutcome.Unavailable)
        return null
    }
    return signal
}

private const val LOCKOUT_TICK_MS = 250L
