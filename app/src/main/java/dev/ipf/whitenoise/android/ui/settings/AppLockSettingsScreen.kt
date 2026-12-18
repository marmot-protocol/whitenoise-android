@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import android.os.CancellationSignal
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.AppLockMethod
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.changePasscodeLock
import dev.ipf.whitenoise.android.state.disableAppLock
import dev.ipf.whitenoise.android.state.enablePasscodeLock
import dev.ipf.whitenoise.android.state.isStrongBiometricAvailable
import dev.ipf.whitenoise.android.state.switchToDeviceCredentialLock
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.common.PasscodeBiometricFrameworkOutcome
import dev.ipf.whitenoise.android.ui.common.launchPasscodeBiometricFrameworkPrompt
import dev.ipf.whitenoise.android.ui.findActivity
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.launch

/** Selected App Lock mode shown on [AppLockSettingsScreen]. */
internal enum class AppLockSelectedOption {
    Off,
    DeviceScreenLock,
    WhiteNoisePasscode,
}

/** Resolves the current live selection for [appLock] given device screen-lock availability [deviceSecure]. */
internal fun currentAppLockOption(
    appLock: AppLockController,
    deviceSecure: Boolean,
): AppLockSelectedOption =
    when {
        !appLock.required -> AppLockSelectedOption.Off
        appLock.usesPasscodeCover -> AppLockSelectedOption.WhiteNoisePasscode
        deviceSecure -> AppLockSelectedOption.DeviceScreenLock
        else -> AppLockSelectedOption.Off
    }

/** Summary string resource displayed on Privacy & Security's App lock row. */
internal fun appLockSummaryRes(
    appLock: AppLockController,
    deviceSecure: Boolean,
): Int =
    when (currentAppLockOption(appLock, deviceSecure)) {
        AppLockSelectedOption.Off -> R.string.app_lock_method_off
        AppLockSelectedOption.DeviceScreenLock -> R.string.app_lock_method_device
        AppLockSelectedOption.WhiteNoisePasscode -> R.string.app_lock_method_passcode
    }

/**
 * Dedicated App Lock settings destination (Privacy & Security -> App lock).
 *
 * Lets the user choose Off, Device screen lock, or White Noise passcode directly before activation,
 * manage passcode/biometrics, and configure Auto-lock. Turning off, switching methods, changing the passcode,
 * enabling biometrics, or weakening Auto-lock requires verifying the current credential first (and in passcode
 * mode always requires the White Noise passcode, never the OS device PIN).
 */
@Suppress("LongMethod", "LongParameterList")
@Composable
internal fun AppLockSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    deviceCredentialAvailableOverride: Boolean? = null,
    strongBiometricAvailableOverride: Boolean? = null,
    appLockChallenge: RawKeyExportAuthentication? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appLock = appState.appLock
    LifecycleResumeEffect(appState) {
        appLock.refreshCredentialAvailability()
        onPauseOrDispose { }
    }
    val deviceSecure = deviceCredentialAvailableOverride ?: appLock.deviceCredentialAvailable
    val strongBiometricAvailable =
        strongBiometricAvailableOverride ?: remember(context, deviceSecure) { isStrongBiometricAvailable(context) }
    val selectedOption = currentAppLockOption(appLock, deviceSecure)
    val effectiveLocked = selectedOption != AppLockSelectedOption.Off
    val passcodeMode = selectedOption == AppLockSelectedOption.WhiteNoisePasscode

    // Settings changes in passcode mode require the current passcode directly (allowBiometricShortcut = false).
    val defaultChallenge =
        rememberAppLockSensitiveChallenge(
            appState = appState,
            title =
                if (appLock.usesPasscodeCover) {
                    R.string.app_lock_passcode_auth_title
                } else {
                    R.string.require_device_authentication
                },
            allowBiometricShortcut = false,
            onUnavailable = { appState.present(R.string.toast_app_lock_screen_lock_required) },
        )
    val challenge = appLockChallenge ?: defaultChallenge

    var setupRequest by remember { mutableStateOf<PasscodeSetupRequest?>(null) }

    fun openSetup(changing: Boolean) {
        setupRequest = PasscodeSetupRequest(changing, appLock.foregroundAccessGeneration)
    }
    var autoLockPicker by rememberSaveable { mutableStateOf(false) }
    var biometricEnrollSignal by remember { mutableStateOf<CancellationSignal?>(null) }
    var biometricEnrollRequest by remember { mutableStateOf<Any?>(null) }

    fun cancelEnrollment() {
        biometricEnrollRequest = null
        biometricEnrollSignal?.cancel()
        biometricEnrollSignal = null
    }

    LaunchedEffect(effectiveLocked) {
        if (!effectiveLocked) autoLockPicker = false
    }
    DisposableEffect(Unit) {
        onDispose { cancelEnrollment() }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        setupRequest = null
        cancelEnrollment()
    }

    val delayLabels = AppLockDelay.entries.associateWith { stringResource(it.labelRes) }
    val selectMethod: (AppLockSelectedOption) -> Unit = { target ->
        if (target != selectedOption) {
            when (target) {
                AppLockSelectedOption.Off -> {
                    requestAppLockRequiredChange(
                        required = false,
                        currentRequired = appLock.required,
                        credentialAvailable = effectiveLocked,
                        challenge = challenge,
                    ) {
                        scope.launch {
                            if (!appLock.disableAppLock()) appState.present(R.string.app_lock_auth_unavailable)
                        }
                    }
                }
                AppLockSelectedOption.DeviceScreenLock -> {
                    if (!deviceSecure) {
                        appState.present(R.string.toast_app_lock_screen_lock_required)
                    } else if (passcodeMode) {
                        challenge.request {
                            scope.launch {
                                if (!appLock.switchToDeviceCredentialLock()) {
                                    appState.present(R.string.toast_app_lock_screen_lock_required)
                                }
                            }
                        }
                    } else {
                        appLock.updateRequired(true)
                    }
                }
                AppLockSelectedOption.WhiteNoisePasscode -> {
                    if (selectedOption == AppLockSelectedOption.DeviceScreenLock) {
                        challenge.request { openSetup(changing = false) }
                    } else {
                        openSetup(changing = false)
                    }
                }
            }
        }
    }

    val toggleBiometrics: (Boolean) -> Unit = { enable ->
        if (!enable) {
            cancelEnrollment()
            scope.launch {
                if (!appLock.passcode.updateBiometricEnabled(false)) appState.present(R.string.app_lock_auth_unavailable)
            }
        } else if (strongBiometricAvailable && passcodeMode) {
            challenge.request {
                val host = context.findActivity()
                if (host == null) {
                    appState.present(R.string.app_lock_auth_unavailable)
                } else {
                    val generation = appLock.passcode.credentialGeneration.get()
                    val foregroundGeneration = appLock.foregroundAccessGeneration
                    cancelEnrollment()
                    val enrollment = Any()
                    biometricEnrollRequest = enrollment
                    biometricEnrollSignal =
                        launchPasscodeBiometricFrameworkPrompt(
                            host = host,
                            title = R.string.app_lock_biometric_enroll_title,
                            subtitle = R.string.app_lock_biometric_enroll_subtitle,
                            negativeLabel = R.string.cancel,
                            enrollNewKey = true,
                        ) { outcome ->
                            if (biometricEnrollRequest !== enrollment) return@launchPasscodeBiometricFrameworkPrompt
                            biometricEnrollRequest = null
                            biometricEnrollSignal = null
                            if (outcome == PasscodeBiometricFrameworkOutcome.Verified &&
                                appLock.foregroundWorkAllowed &&
                                appLock.foregroundAccessGeneration == foregroundGeneration &&
                                appLock.passcode.method == AppLockMethod.Passcode &&
                                appLock.passcode.credentialGeneration.get() == generation
                            ) {
                                scope.launch {
                                    if (!appLock.passcode.updateBiometricEnabled(true)) {
                                        appState.present(R.string.app_lock_auth_unavailable)
                                    }
                                }
                            } else if (outcome == PasscodeBiometricFrameworkOutcome.Unavailable) {
                                appState.present(R.string.app_lock_auth_unavailable)
                            }
                        }
                }
            }
        }
    }

    SettingsScaffold(title = stringResource(R.string.require_app_unlock), onBack = onBack) {
        SettingsList {
            item(key = "search.AppLock.1") { SettingsSection(stringResource(R.string.app_lock_method_section)) }
            item(key = "search.AppLock.2") {
                SettingsGroup(
                    modifier = Modifier.testTag("app_lock.method.group"),
                    destination = SettingsDetail.AppLock,
                    surface = "app-lock-method",
                ) {
                    row("method_off") { rowContext ->
                        SettingsChoice(
                            context = rowContext,
                            title = stringResource(R.string.app_lock_method_off),
                            subtitle = stringResource(R.string.app_lock_method_off_detail),
                            selected = selectedOption == AppLockSelectedOption.Off,
                            onClick = { selectMethod(AppLockSelectedOption.Off) },
                            modifier = Modifier.testTag("app_lock.method.off"),
                        )
                    }
                    row("method_device") { rowContext ->
                        SettingsChoice(
                            context = rowContext,
                            title = stringResource(R.string.app_lock_method_device),
                            subtitle =
                                stringResource(
                                    if (deviceSecure) {
                                        R.string.app_lock_method_device_detail
                                    } else {
                                        R.string.app_lock_setup_detail
                                    },
                                ),
                            selected = selectedOption == AppLockSelectedOption.DeviceScreenLock,
                            onClick = { selectMethod(AppLockSelectedOption.DeviceScreenLock) },
                            enabled = deviceSecure,
                            modifier = Modifier.testTag("app_lock.method.device"),
                        )
                    }
                    row("method_passcode") { rowContext ->
                        SettingsChoice(
                            context = rowContext,
                            title = stringResource(R.string.app_lock_method_passcode),
                            subtitle = stringResource(R.string.app_lock_method_passcode_detail),
                            selected = selectedOption == AppLockSelectedOption.WhiteNoisePasscode,
                            onClick = { selectMethod(AppLockSelectedOption.WhiteNoisePasscode) },
                            modifier = Modifier.testTag("app_lock.method.passcode"),
                        )
                    }
                    if (!deviceSecure) {
                        actionRow(
                            "security_settings",
                            R.string.open_android_security_settings,
                            { openAndroidSecuritySettings(context) },
                            R.drawable.ic_open_in_new,
                            R.string.explanation_privacy_security_settings,
                            modifier = Modifier.testTag("app_lock.security_settings"),
                        )
                    }
                }
            }
            if (passcodeMode) {
                item(key = "search.AppLock.3") { SettingsSection(stringResource(R.string.app_lock_passcode_section)) }
                item(key = "search.AppLock.4") {
                    SettingsGroup(
                        modifier = Modifier.testTag("app_lock.passcode.group"),
                        destination = SettingsDetail.AppLock,
                        surface = "app-lock-passcode",
                    ) {
                        linkRow(
                            "change_passcode",
                            R.string.app_lock_change_passcode,
                            { challenge.request { openSetup(changing = true) } },
                            R.drawable.ic_settings_key,
                            R.string.explanation_privacy_app_lock_change_passcode,
                            subtitleRes = R.string.app_lock_change_passcode_detail,
                            modifier = Modifier.testTag("app_lock.change_passcode"),
                        )
                        val bioSubtitle =
                            when {
                                appLock.passcode.biometricInvalidated -> R.string.app_lock_biometric_invalidated_setting
                                !strongBiometricAvailable -> R.string.app_lock_biometric_shortcut_unavailable
                                else -> R.string.app_lock_biometric_shortcut_detail
                            }
                        switchRow(
                            "biometric_shortcut",
                            R.string.app_lock_biometric_shortcut,
                            appLock.passcode.biometricEnabled,
                            toggleBiometrics,
                            R.drawable.ic_fingerprint,
                            R.string.explanation_privacy_app_lock_biometrics,
                            subtitleRes = bioSubtitle,
                            enabled = strongBiometricAvailable || appLock.passcode.biometricEnabled,
                            modifier = Modifier.testTag("app_lock.biometric_shortcut"),
                        )
                    }
                }
            }
            if (effectiveLocked) {
                item(key = "search.AppLock.5") { SettingsSection(stringResource(R.string.auto_lock)) }
                item(key = "search.AppLock.6") {
                    SettingsGroup(
                        modifier = Modifier.testTag("app_lock.auto_lock.group"),
                        destination = SettingsDetail.AppLock,
                        surface = "app-lock-auto-lock",
                    ) {
                        linkRow(
                            "auto_lock",
                            R.string.auto_lock,
                            { autoLockPicker = true },
                            R.drawable.ic_lock_clock,
                            R.string.explanation_privacy_auto_lock,
                            value = { delayLabels.getValue(appLock.lockDelay) },
                            modifier = Modifier.testTag("app_lock.auto_lock"),
                        )
                    }
                }
            }
        }
    }

    setupRequest?.let { request ->
        AppLockPasscodeSetupDialog(
            changing = request.changing,
            initialKind = appLock.passcode.kind,
            onDismiss = { setupRequest = null },
            onSave = { raw, kind ->
                when {
                    setupRequest != request || appLock.foregroundAccessGeneration != request.foregroundGeneration -> false
                    request.changing -> appLock.changePasscodeLock(raw, kind)
                    else -> appLock.enablePasscodeLock(raw, kind)
                }
            },
        )
    }

    if (autoLockPicker) {
        ChoiceDialog(
            title = stringResource(R.string.auto_lock),
            values = AppLockDelay.entries,
            selected = appLock.lockDelay,
            label = delayLabels::getValue,
            onDismiss = { autoLockPicker = false },
            onSelect = { selected ->
                autoLockPicker = false
                requestAppLockDelayChange(
                    selected = selected,
                    currentDelay = appLock.lockDelay,
                    required = appLock.required,
                    credentialAvailable = effectiveLocked,
                    challenge = challenge,
                    apply = appLock::updateDelay,
                )
            },
        )
    }
}

private data class PasscodeSetupRequest(
    val changing: Boolean,
    val foregroundGeneration: Long,
)

private fun openAndroidSecuritySettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
}
