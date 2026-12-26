package dev.ipf.whitenoise.android.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.BlockListMirror
import dev.ipf.whitenoise.android.state.ProductObservation
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.recordProductObservation
import dev.ipf.whitenoise.android.state.setDefaultDisappearingMessagesSeconds
import dev.ipf.whitenoise.android.state.turnOnWipeWhenUnlinked
import dev.ipf.whitenoise.android.state.wipeWhenUnlinked
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.group.DefaultDisappearingTimerDialog
import dev.ipf.whitenoise.android.ui.group.disappearingMessagesLabel
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.launch

internal const val WIPE_WHEN_UNLINKED_TAG = "privacy.wipe_when_unlinked"

/**
 * Privacy & Security: device protection switches, the auto-lock choice once device authentication is on, and the
 * Diagnostics & Improvements link with a truthful one-word summary. Screen security stays one combined control
 * because the app owns one secure-window flag (D05).
 */
@Suppress("LongMethod", "LongParameterList")
@Composable
internal fun DevicePrivacyScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onOpenBlockedUsers: () -> Unit = {},
    onOpenNetworkProxy: () -> Unit = {},
    credentialAvailableOverride: Boolean? = null,
    appLockChallenge: RawKeyExportAuthentication? = null,
    quantumSafeReady: Boolean = rememberQuantumSafeReady(appState, appState.activeAccountRef),
    networkProxySummaryOverride: Int? = null,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { appState.recordProductObservation(ProductObservation.PRIVACY) }
    refreshDevicePrivacyOnEntry(appState)
    val networkProxySummaryRes = rememberNetworkProxySummaryRes(appState, networkProxySummaryOverride)
    val secure = credentialAvailableOverride ?: appState.appLock.credentialAvailable
    val authenticationEnabled = secure && appState.appLock.required
    val effectiveAppLockChallenge = rememberDevicePrivacyAppLockChallenge(appState, appLockChallenge)
    var autoLockPicker by rememberSaveable { mutableStateOf(false) }
    var wipeWhenUnlinked by remember { mutableStateOf(appState.wipeWhenUnlinked) }
    var disappearingAccount by rememberSaveable(appState.activeAccountRef) { mutableStateOf<String?>(null) }
    val defaultDisappearingDurations by appState.defaultDisappearingMessagesPreferences.durations.collectAsState()
    val defaultDisappearingSeconds =
        appState.defaultDisappearingMessagesPreferences.durationFor(
            appState.activeAccountRef,
            defaultDisappearingDurations,
        )
    LaunchedEffect(authenticationEnabled) { if (!authenticationEnabled) autoLockPicker = false }
    val delayLabels = AppLockDelay.entries.associateWith { stringResource(it.labelRes) }
    SettingsScaffold(title = stringResource(R.string.settings_privacy_security), onBack = onBack) {
        SettingsList {
            item(key = "search.DevicePrivacy.1") { SettingsSection(stringResource(R.string.device_protection)) }
            item(key = "search.DevicePrivacy.2") {
                SettingsGroup(
                    modifier = Modifier.testTag("privacy.device_protection.group"),
                    destination = SettingsDetail.DevicePrivacy,
                    surface = "device-protection",
                ) {
                    devicePrivacySwitches(appState)
                    switchRow(
                        "wipe_when_unlinked",
                        R.string.wipe_when_unlinked,
                        wipeWhenUnlinked,
                        { on ->
                            wipeWhenUnlinked = on
                            applyWipeWhenUnlinkedChange(appState, on, { wipeWhenUnlinked }) {
                                wipeWhenUnlinked = false
                            }
                        },
                        R.drawable.ic_delete_sweep,
                        R.string.explanation_privacy_wipe_when_unlinked,
                        R.string.wipe_when_unlinked_detail,
                        modifier = Modifier.testTag(WIPE_WHEN_UNLINKED_TAG),
                    )
                    switchRow(
                        "device_authentication",
                        R.string.require_device_authentication,
                        authenticationEnabled,
                        { enabled ->
                            requestAppLockRequiredChange(
                                enabled,
                                appState.appLock.required,
                                secure,
                                effectiveAppLockChallenge,
                                appState.appLock::updateRequired,
                            )
                        },
                        R.drawable.ic_fingerprint,
                        R.string.explanation_privacy_device_auth,
                        if (secure) R.string.app_lock_enabled_detail else R.string.app_lock_setup_detail,
                        modifier = Modifier.testTag("privacy.device_authentication"),
                        enabled = secure,
                    )
                    if (!secure) {
                        actionRow(
                            "security_settings",
                            R.string.open_android_security_settings,
                            {
                                runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
                            },
                            R.drawable.ic_open_in_new,
                            R.string.explanation_privacy_security_settings,
                        )
                    }
                    if (authenticationEnabled) {
                        linkRow(
                            "auto_lock",
                            R.string.auto_lock,
                            { autoLockPicker = true },
                            R.drawable.ic_lock_clock,
                            R.string.explanation_privacy_auto_lock,
                            value = { delayLabels.getValue(appState.appLock.lockDelay) },
                        )
                    }
                }
            }
            devicePrivacyBlockedUsersSection(appState, onOpenBlockedUsers)
            devicePrivacyMessageAndDiagnosticsSections(
                appState = appState,
                activeAccountRef = appState.activeAccountRef,
                defaultDisappearingSeconds = defaultDisappearingSeconds,
                networkProxySummaryRes = networkProxySummaryRes,
                onOpenDefaultDisappearing = { disappearingAccount = appState.activeAccountRef },
                onOpenNetworkProxy = onOpenNetworkProxy,
                onOpenDiagnostics = onOpenDiagnostics,
            )
            if (quantumSafeReady) {
                item(key = "privacy.quantum_safe_ready") { QuantumSafeReadyFooter(quantumSafeReady) }
            }
        }
    }
    if (autoLockPicker) {
        ChoiceDialog(
            title = stringResource(R.string.auto_lock),
            values = AppLockDelay.entries,
            selected = appState.appLock.lockDelay,
            label = delayLabels::getValue,
            onDismiss = { autoLockPicker = false },
            onSelect = { selected ->
                autoLockPicker = false
                requestAppLockDelayChange(
                    selected = selected,
                    currentDelay = appState.appLock.lockDelay,
                    required = appState.appLock.required,
                    credentialAvailable = secure,
                    challenge = effectiveAppLockChallenge,
                    apply = appState.appLock::updateDelay,
                )
            },
        )
    }
    disappearingAccount?.let { targetAccountRef ->
        // A Settings default is a short familiar list, so it is a radio choice dialog, not the chat's sheet (#4094).
        DefaultDisappearingTimerDialog(
            currentSecs = defaultDisappearingSeconds,
            explainer = stringResource(R.string.default_disappearing_messages_picker_detail),
            onDismiss = { disappearingAccount = null },
            onPick = { seconds ->
                appState.setDefaultDisappearingMessagesSeconds(seconds, targetAccountRef)
                disappearingAccount = null
            },
        )
    }
}

/** Device-wide protections that take effect immediately without a credential challenge. */
private fun SettingsGroupScope.devicePrivacySwitches(appState: WhiteNoiseAppState) {
    switchRow(
        "screen_security",
        R.string.allow_chat_screenshots,
        !appState.allowChatScreenshotsInChats,
        { appState.updateAllowChatScreenshotsInChats(!it) },
        R.drawable.ic_screenshot_monitor,
        R.string.explanation_privacy_screen_security,
        R.string.allow_chat_screenshots_subtitle,
    )
    switchRow(
        "incognito_keyboard",
        R.string.force_incognito_keyboard,
        appState.forceIncognitoKeyboard,
        { appState.updateForceIncognitoKeyboard(it) },
        R.drawable.ic_keyboard,
        R.string.explanation_privacy_incognito_keyboard,
        R.string.incognito_keyboard_detail,
    )
    switchRow(
        "ask_before_opening_files",
        R.string.ask_before_opening_files,
        appState.settings.askBeforeOpeningFiles,
        appState.settings::updateAskBeforeOpeningFiles,
        R.drawable.ic_open_in_new,
        R.string.explanation_privacy_external_files,
    )
}

/** Updates wipe-when-unlinked; turning it on runs asynchronously until MDK confirms the account list. */
private fun applyWipeWhenUnlinkedChange(
    appState: WhiteNoiseAppState,
    enabled: Boolean,
    isStillEnabled: () -> Boolean,
    onRevert: () -> Unit,
) {
    if (!enabled) {
        appState.wipeWhenUnlinked = false
        return
    }
    appState.mutationsScope.launch {
        // The setting turns on after MDK's account list is read; until then it is off.
        if (!appState.turnOnWipeWhenUnlinked(isStillEnabled)) onRevert()
    }
}

/** Supplies the screen-lock challenge for App Lock weakening changes, or a test override. */
@Composable
private fun rememberDevicePrivacyAppLockChallenge(
    appState: WhiteNoiseAppState,
    override: RawKeyExportAuthentication?,
): RawKeyExportAuthentication {
    val defaultChallenge =
        rememberDeviceCredentialChallenge(R.string.require_device_authentication) { appState.present(it) }
    return override ?: defaultChallenge
}

/** Blocked users section of [DevicePrivacyScreen], shown when anyone is blocked or the list is unavailable. */
private fun LazyListScope.devicePrivacyBlockedUsersSection(
    appState: WhiteNoiseAppState,
    onOpenBlockedUsers: () -> Unit,
) {
    if (!appState.runtimeMirrors.blocks.offersBlockedUsersRow()) return
    item(key = "search.DevicePrivacy.3") { SettingsSection(stringResource(R.string.blocked_users)) }
    item(key = "search.DevicePrivacy.4") {
        SettingsGroup(modifier = Modifier.testTag("privacy.blocked_users.group")) {
            linkRow(
                "blocked_users",
                R.string.blocked_users,
                onOpenBlockedUsers,
                iconRes = R.drawable.ic_block,
                explanationRes = R.string.explanation_privacy_blocked_users,
                value = {
                    appState.runtimeMirrors.blocks.users.size
                        .toString()
                },
                routeKey = SettingsDetail.BlockedUsers,
            )
        }
    }
}

/** Network, default disappearing timer, and diagnostics sections of [DevicePrivacyScreen]. */
@Suppress("LongParameterList")
private fun LazyListScope.devicePrivacyMessageAndDiagnosticsSections(
    appState: WhiteNoiseAppState,
    activeAccountRef: String?,
    defaultDisappearingSeconds: Long,
    networkProxySummaryRes: Int?,
    onOpenDefaultDisappearing: () -> Unit,
    onOpenNetworkProxy: () -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    val summary =
        diagnosticsSummaryRes(
            usageGranted = appState.diagnostics.granted,
            auditLogsEnabled = appState.auditLogSettings?.enabled == true,
        )
    item(key = "search.DevicePrivacy.9") { SettingsSection(stringResource(R.string.network_proxy_section_network)) }
    item(key = "search.DevicePrivacy.10") {
        SettingsGroup(modifier = Modifier.testTag("privacy.network_proxy.group")) {
            linkRow(
                "network_proxy",
                R.string.network_proxy_title,
                onOpenNetworkProxy,
                iconRes = R.drawable.ic_dns,
                explanationRes = R.string.explanation_privacy_network_proxy,
                value = { networkProxySummaryRes?.let { stringResource(it) }.orEmpty() },
                routeKey = SettingsDetail.NetworkProxy,
            )
        }
    }
    item(key = "search.DevicePrivacy.5") { SettingsSection(stringResource(R.string.message_privacy)) }
    item(key = "search.DevicePrivacy.6") {
        SettingsGroup(modifier = Modifier.testTag("privacy.default_disappearing.group")) {
            linkRow(
                "default_disappearing_messages",
                R.string.default_disappearing_messages,
                onOpenDefaultDisappearing,
                iconRes = R.drawable.ic_timer,
                explanationRes = R.string.explanation_privacy_default_disappearing,
                subtitleRes = R.string.default_disappearing_messages_detail,
                value = { disappearingMessagesLabel(defaultDisappearingSeconds) },
                enabled = activeAccountRef != null,
            )
        }
    }
    item(key = "search.DevicePrivacy.7") { SettingsSection(stringResource(R.string.diagnostics)) }
    item(key = "search.DevicePrivacy.8") {
        SettingsGroup(modifier = Modifier.testTag("privacy.diagnostics.group")) {
            linkRow(
                "diagnostics",
                R.string.diagnostics_improvements,
                onOpenDiagnostics,
                iconRes = R.drawable.ic_monitoring,
                explanationRes = R.string.explanation_privacy_diagnostics_link,
                value = { stringResource(summary) },
                routeKey = SettingsDetail.DiagnosticsImprovements,
            )
        }
    }
}

/**
 * Gates disabling App Lock behind a verified device-credential challenge whenever App Lock is active (#5130).
 * Enabling App Lock applies immediately without an extra prompt.
 */
internal fun requestAppLockRequiredChange(
    required: Boolean,
    currentRequired: Boolean,
    credentialAvailable: Boolean,
    challenge: RawKeyExportAuthentication,
    apply: (Boolean) -> Unit,
) {
    if (!required && currentRequired && credentialAvailable) {
        challenge.request { apply(false) }
    } else {
        apply(required)
    }
}

/**
 * Gates weakening the Auto-Lock timeout (increasing [AppLockDelay.delayMillis]) behind a verified device-credential
 * challenge whenever App Lock is active (#5130). Tightening to a shorter or equal timeout applies immediately.
 */
@Suppress("LongParameterList")
internal fun requestAppLockDelayChange(
    selected: AppLockDelay,
    currentDelay: AppLockDelay,
    required: Boolean,
    credentialAvailable: Boolean,
    challenge: RawKeyExportAuthentication,
    apply: (AppLockDelay) -> Unit,
) {
    val weakens = required && credentialAvailable && selected.delayMillis > currentDelay.delayMillis
    if (weakens) {
        challenge.request { apply(selected) }
    } else {
        apply(selected)
    }
}

/**
 * Blocked users earns a row only when someone is blocked, or when the list is unavailable and its screen says so;
 * an empty list has nothing to manage, and people are blocked from their profiles.
 */
internal fun BlockListMirror.offersBlockedUsersRow(): Boolean = users.isNotEmpty() || !available

/** One word for the state of both sharing controls: On, Usage, Logs or Off. */
internal fun diagnosticsSummaryRes(
    usageGranted: Boolean,
    auditLogsEnabled: Boolean,
): Int =
    when {
        usageGranted && auditLogsEnabled -> R.string.diagnostics_summary_on
        usageGranted -> R.string.diagnostics_summary_usage
        auditLogsEnabled -> R.string.diagnostics_summary_logs
        else -> R.string.usage_diagnostics_off
    }

/** Refreshes the Android credential after returning from system settings, and account policy on runtime changes. */
@Composable
private fun refreshDevicePrivacyOnEntry(appState: WhiteNoiseAppState) {
    LifecycleResumeEffect(appState) {
        appState.appLock.refreshCredentialAvailability()
        onPauseOrDispose { }
    }
    if (LocalFirstRunSettings.current?.runtimeReady != false) {
        LaunchedEffect(appState.runtimeGeneration) { appState.refreshSecurityPrivacySettings() }
    }
}
