package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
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
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
@Composable
internal fun DevicePrivacyScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit = {},
    onOpenBlockedUsers: () -> Unit = {},
    credentialAvailableOverride: Boolean? = null,
    appLockChallenge: RawKeyExportAuthentication? = null,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { appState.recordProductObservation(ProductObservation.PRIVACY) }
    refreshDevicePrivacyOnEntry(appState)
    val secure = credentialAvailableOverride ?: appState.appLock.credentialAvailable
    val authenticationEnabled = secure && appState.appLock.required
    val effectiveAppLockChallenge = rememberDevicePrivacyAppLockChallenge(appState, appLockChallenge)
    var autoLockPicker by rememberSaveable { mutableStateOf(false) }
    var wipeWhenUnlinked by remember { mutableStateOf(appState.wipeWhenUnlinked) }
    var defaultDisappearingPicker by rememberSaveable(appState.activeAccountRef) { mutableStateOf(false) }
    val defaultDisappearingDurations by appState.defaultDisappearingMessagesPreferences.durations.collectAsState()
    val activeAccountRef = appState.activeAccountRef
    val defaultDisappearingSeconds =
        appState.defaultDisappearingMessagesPreferences.durationFor(
            accountRef = activeAccountRef,
            snapshot = defaultDisappearingDurations,
        )
    LaunchedEffect(authenticationEnabled) {
        if (!authenticationEnabled) autoLockPicker = false
    }
    val delayLabels = AppLockDelay.entries.associateWith { stringResource(it.labelRes) }
    val summary =
        diagnosticsSummaryRes(
            usageGranted = appState.diagnostics.granted,
            auditLogsEnabled = appState.auditLogSettings?.enabled == true,
        )
    SettingsScaffold(title = stringResource(R.string.settings_privacy_security), onBack = onBack) {
        SettingsList {
            item(key = "search.DevicePrivacy.1") { SettingsSection(stringResource(R.string.device_protection)) }
            item(key = "search.DevicePrivacy.2") {
                SettingsGroup(
                    modifier = Modifier.testTag("privacy.device_protection.group"),
                    destination = SettingsDetail.DevicePrivacy,
                    surface = "device-protection",
                ) {
                    row("screen_security") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.allow_chat_screenshots),
                            checked = !appState.allowChatScreenshotsInChats,
                            onCheckedChange = { appState.updateAllowChatScreenshotsInChats(!it) },
                            subtitle = stringResource(R.string.allow_chat_screenshots_subtitle),
                            explanation = stringResource(R.string.explanation_privacy_screen_security),
                            leading = { SettingsLeadingIcon(R.drawable.ic_screenshot_monitor) },
                        )
                    }
                    row("incognito_keyboard") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.force_incognito_keyboard),
                            checked = appState.forceIncognitoKeyboard,
                            onCheckedChange = { appState.updateForceIncognitoKeyboard(it) },
                            subtitle = stringResource(R.string.incognito_keyboard_detail),
                            explanation = stringResource(R.string.explanation_privacy_incognito_keyboard),
                            leading = { SettingsLeadingIcon(R.drawable.ic_keyboard) },
                        )
                    }
                    row("wipe_when_unlinked") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.wipe_when_unlinked),
                            checked = wipeWhenUnlinked,
                            modifier = Modifier.testTag(WIPE_WHEN_UNLINKED_TAG),
                            onCheckedChange = { on ->
                                wipeWhenUnlinked = on
                                applyWipeWhenUnlinkedChange(appState, on, { wipeWhenUnlinked }) {
                                    wipeWhenUnlinked = false
                                }
                            },
                            subtitle = stringResource(R.string.wipe_when_unlinked_detail),
                            explanation = stringResource(R.string.explanation_privacy_wipe_when_unlinked),
                            leading = { SettingsLeadingIcon(R.drawable.ic_delete_sweep) },
                        )
                    }
                    row("device_authentication") { rowContext ->
                        SettingsSwitch(
                            context = rowContext,
                            title = stringResource(R.string.require_device_authentication),
                            checked = authenticationEnabled,
                            modifier = Modifier.testTag("privacy.device_authentication"),
                            onCheckedChange = { enabled ->
                                requestAppLockRequiredChange(
                                    enabled,
                                    appState.appLock.required,
                                    secure,
                                    effectiveAppLockChallenge,
                                    appState.appLock::updateRequired,
                                )
                            },
                            subtitle =
                                stringResource(
                                    if (secure) R.string.app_lock_enabled_detail else R.string.app_lock_setup_detail,
                                ),
                            enabled = secure,
                            explanation = stringResource(R.string.explanation_privacy_device_auth),
                            leading = { SettingsLeadingIcon(R.drawable.ic_fingerprint) },
                        )
                    }
                    if (!secure) {
                        row("security_settings") { rowContext ->
                            SettingsAction(
                                context = rowContext,
                                title = stringResource(R.string.open_android_security_settings),
                                onClick = { openSecuritySettings(context) },
                                explanation = stringResource(R.string.explanation_privacy_security_settings),
                                leading = { SettingsLeadingIcon(R.drawable.ic_open_in_new) },
                            )
                        }
                    }
                    if (authenticationEnabled) {
                        row("auto_lock") { rowContext ->
                            SettingsLink(
                                context = rowContext,
                                title = stringResource(R.string.auto_lock),
                                onClick = { autoLockPicker = true },
                                value = delayLabels.getValue(appState.appLock.lockDelay),
                                explanation = stringResource(R.string.explanation_privacy_auto_lock),
                                leading = { SettingsLeadingIcon(R.drawable.ic_lock_clock) },
                            )
                        }
                    }
                }
            }
            if (appState.runtimeMirrors.blocks.offersBlockedUsersRow()) {
                item(key = "search.DevicePrivacy.3") { SettingsSection(stringResource(R.string.blocked_users)) }
                item(key = "search.DevicePrivacy.4") {
                    SettingsGroup(modifier = Modifier.testTag("privacy.blocked_users.group")) {
                        row("blocked_users") { rowContext ->
                            SettingsLink(
                                context = rowContext,
                                title = stringResource(R.string.blocked_users),
                                routeKey = SettingsDetail.BlockedUsers,
                                onClick = onOpenBlockedUsers,
                                explanation = stringResource(R.string.explanation_privacy_blocked_users),
                                value =
                                    appState.runtimeMirrors.blocks.users.size
                                        .toString(),
                                leading = { SettingsLeadingIcon(R.drawable.ic_block) },
                            )
                        }
                    }
                }
            }
            item(key = "search.DevicePrivacy.5") { SettingsSection(stringResource(R.string.message_privacy)) }
            item(key = "search.DevicePrivacy.6") {
                SettingsGroup(modifier = Modifier.testTag("privacy.default_disappearing.group")) {
                    row("default_disappearing_messages") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.default_disappearing_messages),
                            onClick = { defaultDisappearingPicker = true },
                            value = disappearingMessagesLabel(defaultDisappearingSeconds),
                            subtitle = stringResource(R.string.default_disappearing_messages_detail),
                            enabled = activeAccountRef != null,
                            explanation = stringResource(R.string.explanation_privacy_default_disappearing),
                            leading = { SettingsLeadingIcon(R.drawable.ic_timer) },
                        )
                    }
                }
            }
            item(key = "search.DevicePrivacy.7") { SettingsSection(stringResource(R.string.diagnostics)) }
            item(key = "search.DevicePrivacy.8") {
                SettingsGroup(modifier = Modifier.testTag("privacy.diagnostics.group")) {
                    row("diagnostics") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.diagnostics_improvements),
                            routeKey = SettingsDetail.DiagnosticsImprovements,
                            onClick = onOpenDiagnostics,
                            value = stringResource(summary),
                            explanation = stringResource(R.string.explanation_privacy_diagnostics_link),
                            leading = { SettingsLeadingIcon(R.drawable.ic_monitoring) },
                        )
                    }
                }
            }
        }
    }
    DevicePrivacyDialogs(
        appState,
        activeAccountRef,
        secure,
        delayLabels,
        effectiveAppLockChallenge,
        autoLockPicker,
        { autoLockPicker = false },
        defaultDisappearingPicker,
        defaultDisappearingSeconds,
        { defaultDisappearingPicker = false },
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
        rememberDeviceCredentialChallenge(R.string.require_device_authentication) {
            appState.present(R.string.toast_app_lock_screen_lock_required)
        }
    return override ?: defaultChallenge
}

/** Renders the auto-lock and default disappearing timer pickers for [DevicePrivacyScreen]. */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
private fun DevicePrivacyDialogs(
    appState: WhiteNoiseAppState,
    activeAccountRef: String?,
    secure: Boolean,
    delayLabels: Map<AppLockDelay, String>,
    challenge: RawKeyExportAuthentication,
    autoLockPicker: Boolean,
    onDismissAutoLock: () -> Unit,
    defaultDisappearingPicker: Boolean,
    defaultDisappearingSeconds: ULong?,
    onDismissDefaultDisappearing: () -> Unit,
) {
    if (autoLockPicker) {
        ChoiceDialog(
            title = stringResource(R.string.auto_lock),
            values = AppLockDelay.entries,
            selected = appState.appLock.lockDelay,
            label = delayLabels::getValue,
            onDismiss = onDismissAutoLock,
            onSelect = { selected ->
                onDismissAutoLock()
                requestAppLockDelayChange(
                    selected = selected,
                    currentDelay = appState.appLock.lockDelay,
                    required = appState.appLock.required,
                    credentialAvailable = secure,
                    challenge = challenge,
                    apply = appState.appLock::updateDelay,
                )
            },
        )
    }
    if (defaultDisappearingPicker) {
        // A Settings default is a short familiar list, so it is a radio choice dialog, not the chat's sheet (#4094).
        DefaultDisappearingTimerDialog(
            currentSecs = defaultDisappearingSeconds,
            explainer = stringResource(R.string.default_disappearing_messages_picker_detail),
            onDismiss = onDismissDefaultDisappearing,
            onPick = { seconds ->
                appState.setDefaultDisappearingMessagesSeconds(seconds = seconds, accountRef = activeAccountRef)
                onDismissDefaultDisappearing()
            },
        )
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

/** Hands off to Android's security settings so the user can set a screen lock. */
private fun openSecuritySettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
}

/** Refreshes the Android credential after returning from system settings, and account policy on runtime changes. */
@Composable
private fun refreshDevicePrivacyOnEntry(appState: WhiteNoiseAppState) {
    LifecycleResumeEffect(appState) {
        appState.appLock.refreshCredentialAvailability()
        onPauseOrDispose { }
    }
    LaunchedEffect(appState.runtimeGeneration) { appState.refreshSecurityPrivacySettings() }
}
