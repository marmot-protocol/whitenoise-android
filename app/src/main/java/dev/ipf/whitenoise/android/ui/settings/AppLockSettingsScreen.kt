@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import android.os.CancellationSignal
import android.provider.Settings
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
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
import dev.ipf.whitenoise.android.state.AppLockPasscodeKind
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Selected App Lock mode shown on [AppLockSettingsScreen]. */
private enum class AppLockSelectedOption {
    Off,
    DeviceScreenLock,
    WhiteNoisePasscode,
}

/** Resolves the current live selection for [appLock] given device screen-lock availability [deviceSecure]. */
private fun currentAppLockOption(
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

/** The active method and platform capabilities displayed by the settings rows. */
private data class AppLockOptions(
    val selection: AppLockSelectedOption,
    val deviceSecure: Boolean,
    val strongBiometricAvailable: Boolean,
) {
    val locked: Boolean get() = selection != AppLockSelectedOption.Off
    val passcodeMode: Boolean get() = selection == AppLockSelectedOption.WhiteNoisePasscode
}

/** Refresh enrollment after every visit to Android settings, even if the device PIN stayed the same. */
@Composable
private fun rememberBiometricAvailability(
    appLock: AppLockController,
    availableOverride: Boolean?,
): Boolean {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var available by remember(context) { mutableStateOf(false) }
    LifecycleResumeEffect(appLock, availableOverride) {
        appLock.refreshCredentialAvailability()
        val check =
            scope.launch {
                if (availableOverride == null) {
                    available = withContext(appLock.persistenceDispatcher) { isStrongBiometricAvailable(context) }
                }
            }
        onPauseOrDispose { check.cancel() }
    }
    return availableOverride ?: available
}

/** Offers one lock method at a time and requires fresh authorization before weakening it. */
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
    val deviceSecure = deviceCredentialAvailableOverride ?: appLock.deviceCredentialAvailable
    val strongBiometricAvailable = rememberBiometricAvailability(appLock, strongBiometricAvailableOverride)
    val options = AppLockOptions(currentAppLockOption(appLock, deviceSecure), deviceSecure, strongBiometricAvailable)
    val defaultChallenge = rememberLockSettingsChallenge(appState)
    val challenge = appLockChallenge ?: defaultChallenge
    val actions = remember(appState, context, scope) { AppLockSettingsActions(appState, context, scope) }
    var autoLockPicker by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(options.locked) {
        if (!options.locked) autoLockPicker = false
    }
    DisposableEffect(actions) { onDispose(actions::cancelEnrollment) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) {
        actions.setupRequest = null
        actions.cancelEnrollment()
    }

    val delayLabels = AppLockDelay.entries.associateWith { stringResource(it.labelRes) }
    SettingsScaffold(title = stringResource(R.string.require_app_unlock), onBack = onBack) {
        SettingsList {
            appLockMethodRows(context, options) { target -> actions.selectMethod(target, options, challenge) }
            if (options.passcodeMode) {
                appLockPasscodeRows(appLock, options, actions, challenge)
            }
            if (options.locked) {
                appLockDelayRows(appLock, delayLabels) { autoLockPicker = true }
            }
        }
    }

    actions.setupRequest?.let { request ->
        AppLockPasscodeSetupDialog(
            changing = request.changing,
            initialKind = appLock.passcode.kind,
            onDismiss = { actions.setupRequest = null },
            onSave = { raw, kind -> actions.saveSetup(request, raw, kind) },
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
                actions.selectDelay(selected, options, challenge)
            },
        )
    }
}

/** Settings changes in passcode mode always require the current typed passcode. */
@Composable
private fun rememberLockSettingsChallenge(appState: WhiteNoiseAppState): RawKeyExportAuthentication =
    rememberAppLockSensitiveChallenge(
        appState = appState,
        title =
            if (appState.appLock.usesPasscodeCover) {
                R.string.app_lock_passcode_auth_title
            } else {
                R.string.require_device_authentication
            },
        allowBiometricShortcut = false,
        onUnavailable = { appState.present(R.string.toast_app_lock_screen_lock_required) },
    )

/** Owns pending setup and enrollment for this settings destination. */
@Stable
private class AppLockSettingsActions(
    private val appState: WhiteNoiseAppState,
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val appLock = appState.appLock
    var setupRequest by mutableStateOf<PasscodeSetupRequest?>(null)
    private var biometricEnrollSignal: CancellationSignal? = null
    private var biometricEnrollRequest: Any? = null

    /** Restricts a new setup dialog to the foreground session that initiated it. */
    fun openSetup(changing: Boolean) {
        setupRequest = PasscodeSetupRequest(changing, appLock.foregroundAccessGeneration)
    }

    /** Rejects a save if the dialog was replaced or the app left the foreground. */
    suspend fun saveSetup(
        request: PasscodeSetupRequest,
        raw: String,
        kind: AppLockPasscodeKind,
    ): Boolean =
        when {
            setupRequest != request -> false
            appLock.foregroundAccessGeneration != request.foregroundGeneration -> false
            request.changing -> appLock.changePasscodeLock(raw, kind)
            else -> appLock.enablePasscodeLock(raw, kind)
        }

    /** Checks the current method before turning off protection or switching to a new credential. */
    fun selectMethod(
        target: AppLockSelectedOption,
        options: AppLockOptions,
        challenge: RawKeyExportAuthentication,
    ) {
        if (target == options.selection) return
        when (target) {
            AppLockSelectedOption.Off -> {
                requestAppLockRequiredChange(
                    required = false,
                    currentRequired = appLock.required,
                    credentialAvailable = options.locked,
                    challenge = challenge,
                ) {
                    scope.launch {
                        if (!appLock.disableAppLock()) appState.present(R.string.app_lock_auth_unavailable)
                    }
                }
            }
            AppLockSelectedOption.DeviceScreenLock -> {
                if (!options.deviceSecure) {
                    appState.present(R.string.toast_app_lock_screen_lock_required)
                } else if (options.passcodeMode) {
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
                if (options.selection == AppLockSelectedOption.DeviceScreenLock) {
                    challenge.request { openSetup(changing = false) }
                } else {
                    openSetup(changing = false)
                }
            }
        }
    }

    /** Applies a longer grace period only after the configured challenge succeeds. */
    fun selectDelay(
        selected: AppLockDelay,
        options: AppLockOptions,
        challenge: RawKeyExportAuthentication,
    ) {
        requestAppLockDelayChange(
            selected = selected,
            currentDelay = appLock.lockDelay,
            required = appLock.required,
            credentialAvailable = options.locked,
            challenge = challenge,
            apply = appLock::updateDelay,
        )
    }

    /** Revokes pending callbacks before asking the platform to dismiss its prompt. */
    fun cancelEnrollment() {
        biometricEnrollRequest = null
        biometricEnrollSignal?.cancel()
        biometricEnrollSignal = null
    }

    /** Disables the shortcut directly or requires the current passcode before enrollment. */
    fun toggleBiometrics(
        enable: Boolean,
        options: AppLockOptions,
        challenge: RawKeyExportAuthentication,
    ) {
        if (!enable) {
            cancelEnrollment()
            persistBiometrics(false)
        } else if (options.strongBiometricAvailable && options.passcodeMode) {
            challenge.request { enrollBiometrics() }
        }
    }

    /** Enables the shortcut only for a verified enrollment in the same foreground and credential session. */
    private fun enrollBiometrics() {
        val host = context.findActivity()
        if (host == null) {
            appState.present(R.string.app_lock_auth_unavailable)
            return
        }
        val generation = appLock.passcode.credentialGeneration.get()
        val foregroundGeneration = appLock.foregroundAccessGeneration
        cancelEnrollment()
        val enrollment = Any()
        biometricEnrollRequest = enrollment
        biometricEnrollSignal =
            launchPasscodeBiometricFrameworkPrompt(
                host = host,
                appLock = appLock,
                scope = scope,
                title = R.string.app_lock_biometric_enroll_title,
                subtitle = R.string.app_lock_biometric_enroll_subtitle,
                negativeLabel = R.string.cancel,
                enrollNewKey = true,
            ) { outcome ->
                if (biometricEnrollRequest !== enrollment) return@launchPasscodeBiometricFrameworkPrompt
                biometricEnrollRequest = null
                biometricEnrollSignal = null
                val sameCredential =
                    appLock.passcode.method == AppLockMethod.Passcode &&
                        appLock.passcode.credentialGeneration.get() == generation
                val sameSession =
                    appLock.foregroundWorkAllowed && appLock.foregroundAccessGeneration == foregroundGeneration
                if (outcome == PasscodeBiometricFrameworkOutcome.Verified && sameCredential && sameSession) {
                    persistBiometrics(true)
                } else if (outcome == PasscodeBiometricFrameworkOutcome.Unavailable) {
                    appState.present(R.string.app_lock_auth_unavailable)
                }
            }
    }

    /** Reports failed shortcut writes without changing the displayed method optimistically. */
    private fun persistBiometrics(enabled: Boolean) {
        scope.launch {
            if (!appLock.passcode.updateBiometricEnabled(enabled)) {
                appState.present(R.string.app_lock_auth_unavailable)
            }
        }
    }
}

/** Shows mutually exclusive method choices and the Android settings link on unsecured devices. */
private fun LazyListScope.appLockMethodRows(
    context: Context,
    options: AppLockOptions,
    selectMethod: (AppLockSelectedOption) -> Unit,
) {
    val selectedOption = options.selection
    val deviceSecure = options.deviceSecure
    val deviceDetail = if (deviceSecure) R.string.app_lock_method_device_detail else R.string.app_lock_setup_detail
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
                    subtitle = stringResource(deviceDetail),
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
}

/** Offers passcode replacement and the optional strong biometric shortcut. */
private fun LazyListScope.appLockPasscodeRows(
    appLock: AppLockController,
    options: AppLockOptions,
    actions: AppLockSettingsActions,
    challenge: RawKeyExportAuthentication,
) {
    val strongBiometricAvailable = options.strongBiometricAvailable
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
                { challenge.request { actions.openSetup(changing = true) } },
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
                { enable -> actions.toggleBiometrics(enable, options, challenge) },
                R.drawable.ic_fingerprint,
                R.string.explanation_privacy_app_lock_biometrics,
                subtitleRes = bioSubtitle,
                enabled = strongBiometricAvailable || appLock.passcode.biometricEnabled,
                modifier = Modifier.testTag("app_lock.biometric_shortcut"),
            )
        }
    }
}

/** Links to Auto-lock settings with the currently configured grace period. */
private fun LazyListScope.appLockDelayRows(
    appLock: AppLockController,
    delayLabels: Map<AppLockDelay, String>,
    onOpen: () -> Unit,
) {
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
                onOpen,
                R.drawable.ic_lock_clock,
                R.string.explanation_privacy_auto_lock,
                value = { delayLabels.getValue(appLock.lockDelay) },
                modifier = Modifier.testTag("app_lock.auto_lock"),
            )
        }
    }
}

private data class PasscodeSetupRequest(
    val changing: Boolean,
    val foregroundGeneration: Long,
)

/** Opens Android security settings when no device lock is configured. */
private fun openAndroidSecuritySettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
}
