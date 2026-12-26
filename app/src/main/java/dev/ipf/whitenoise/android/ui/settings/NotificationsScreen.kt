@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.settings

import android.Manifest
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AppNetworkPolicy
import dev.ipf.whitenoise.android.core.AppNetworkRoute
import dev.ipf.whitenoise.android.notifications.NativePushCapability
import dev.ipf.whitenoise.android.notifications.NotificationBatteryPolicy
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.PushStorageRecovery
import dev.ipf.whitenoise.android.notifications.SpokenAudioAlertPreferences
import dev.ipf.whitenoise.android.notifications.appNotificationSettingsIntent
import dev.ipf.whitenoise.android.notifications.defaultConversationNotificationSettingsTrace
import dev.ipf.whitenoise.android.notifications.launchNotificationSettingsIntent
import dev.ipf.whitenoise.android.notifications.openNotificationBatterySettings
import dev.ipf.whitenoise.android.notifications.openNotificationChannelSettings
import dev.ipf.whitenoise.android.state.NotificationDeliveryMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.notificationProfiles
import dev.ipf.whitenoise.android.state.observedNativePushCapabilityOrNull
import dev.ipf.whitenoise.android.state.refreshNativePushCapabilityInBackground
import dev.ipf.whitenoise.android.ui.common.observeLifecycleEvent
import dev.ipf.whitenoise.android.ui.group.notificationChannelIcon
import dev.ipf.whitenoise.android.ui.group.notificationChannelTitle
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Refreshes Android permission, battery policy, push capability and local settings now and on subsequent resumes. */
@Composable
private fun NotificationStateRefresh(appState: WhiteNoiseAppState) {
    val firstRun = LocalFirstRunSettings.current != null
    LaunchedEffect(appState.activeAccountRef, firstRun) {
        appState.refreshLocalNotificationPermission()
        appState.notificationDelivery.refreshNotificationBatteryPolicyInBackground()
        appState.notificationDelivery.refreshNativePushCapabilityInBackground()
        if (!firstRun) {
            appState.launchMutation { appState.refreshPushStorageRecovery() }
            appState.refreshLocalNotificationSettings()
        }
    }
    observeLifecycleEvent(Lifecycle.Event.ON_RESUME, appState, firstRun, skipInitialReplay = true) {
        appState.refreshLocalNotificationPermission()
        appState.notificationDelivery.refreshNotificationBatteryPolicyInBackground()
        appState.notificationDelivery.refreshNativePushCapabilityInBackground()
        if (!firstRun) appState.launchMutation { appState.refreshPushStorageRecovery() }
    }
}

/** Shows the request or blocked row only until Android allows notifications. */
@Composable
private fun NotificationPermissionPrompt(appState: WhiteNoiseAppState) {
    val context = LocalContext.current
    val firstRun = LocalFirstRunSettings.current != null
    var permissionDenied by rememberSaveable { mutableStateOf(false) }
    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            appState.refreshLocalNotificationPermission()
            permissionDenied = !granted
            if (!granted) appState.present(R.string.toast_notification_permission_denied)
            if (granted && !firstRun) appState.launchMutation { appState.refreshLocalNotificationSettings() }
        }
    if (!appState.localNotificationPermissionGranted) {
        NotificationPermissionGroup(
            denied = permissionDenied,
            onRequest = { permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
            onOpenSettings = { openAppNotificationSettings(context) },
        )
    }
}

/**
 * Notifications overview: the preview switch and links to notification profiles and the sound, delivery and
 * Android settings pages. Detailed controls live on the child pages so this screen stays short. Profiles are their
 * own Settings page, opened through [onOpenProfiles] (#4095).
 */
@Suppress("LongMethod")
@Composable
// One declarative settings screen retains its existing permission and refresh owner.

internal fun NotificationsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenSounds: () -> Unit = {},
    onOpenDelivery: () -> Unit = {},
    onOpenProfiles: () -> Unit = {},
) {
    val context = LocalContext.current
    NotificationStateRefresh(appState)
    val activeProfile = rememberActiveNotificationProfile(appState.notificationProfiles)
    val deliveryValue =
        stringResource(
            when (appState.notificationDeliveryMode()) {
                NotificationDeliveryMode.Fcm -> R.string.notification_delivery_value_push
                NotificationDeliveryMode.Local -> R.string.notification_delivery_value_local
            },
        )

    SettingsScaffold(title = stringResource(R.string.notifications), onBack = onBack) {
        SettingsList {
            if (!appState.localNotificationPermissionGranted) {
                item { NotificationPermissionPrompt(appState) }
            }
            item(key = "search.Notifications.1") {
                val previews = appState.notificationPreviewSettings
                NotificationPreviewControl(
                    state = NotificationPreviewControlState(previews.mode, previews.busy, previews.failed),
                    onChange = { mode -> appState.launchMutation { previews.setMode(mode) } },
                    onRetry = { appState.launchMutation { previews.retry() } },
                )
            }
            item(key = "search.Notifications.2") {
                SettingsGroup(
                    modifier = Modifier.padding(top = WhiteNoiseSpacing.Section),
                    destination = SettingsDetail.Notifications,
                    surface = "notification-options",
                ) {
                    row("profiles") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.notification_profiles_title),
                            value =
                                activeProfile?.let { notificationProfileActiveLabel(it) }
                                    ?: stringResource(R.string.notification_profiles_value_off),
                            routeKey = SettingsDetail.NotificationProfiles,
                            onClick = onOpenProfiles,
                            modifier = Modifier.testTag("notifications.profiles"),
                            explanation = stringResource(R.string.explanation_privacy_notif_profiles),
                            leading = { SettingsLeadingIcon(R.drawable.ic_notifications_paused) },
                        )
                    }
                    row("sounds") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.notification_sounds_vibration),
                            routeKey = SettingsDetail.NotificationSounds,
                            onClick = onOpenSounds,
                            modifier = Modifier.testTag("notifications.sounds"),
                            explanation = stringResource(R.string.explanation_privacy_notif_sounds),
                            leading = { SettingsLeadingIcon(R.drawable.ic_music_note) },
                        )
                    }
                    row("delivery") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.notification_delivery_battery),
                            value = deliveryValue.takeIf { LocalFirstRunSettings.current == null },
                            routeKey = SettingsDetail.NotificationDelivery,
                            onClick = onOpenDelivery,
                            modifier = Modifier.testTag("notifications.delivery"),
                            explanation = stringResource(R.string.explanation_privacy_notif_delivery),
                            leading = { SettingsLeadingIcon(R.drawable.ic_battery_full) },
                        )
                    }
                    row("android_settings") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.android_notification_settings),
                            onClick = { openAppNotificationSettings(context) },
                            modifier = Modifier.testTag("notifications.android-settings"),
                            explanation = stringResource(R.string.explanation_privacy_notif_android_settings),
                            leading = { SettingsLeadingIcon(R.drawable.ic_open_in_new) },
                        )
                    }
                }
            }
        }
    }
}

/** Notification categories, the bundled White Noise sounds and the podcast quiet switch. */
@Composable
internal fun NotificationSoundsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    NotificationStateRefresh(appState)
    val soundLabels = rememberNotificationSoundLabels()

    SettingsScaffold(title = stringResource(R.string.notification_sounds_vibration), onBack = onBack) {
        SettingsList {
            item(key = "search.NotificationSounds.1") {
                SettingsSection(
                    title = stringResource(R.string.notification_categories),
                    explanation = stringResource(R.string.notification_categories_detail),
                )
            }
            item(key = "search.NotificationSounds.2") {
                GlobalNotificationCategories(
                    onOpenChannel = { openNotificationChannelSettings(context, it) },
                    soundLabels = soundLabels,
                    destination = SettingsDetail.NotificationSounds,
                )
            }
            item(key = "search.NotificationSounds.4") {
                SettingsSection(
                    title = stringResource(R.string.notification_tones),
                    explanation = stringResource(R.string.notification_tone_scope),
                )
            }
            item(key = "search.NotificationSounds.5") { NotificationToneControl() }
            item(key = "search.NotificationSounds.7") { SpokenAudioAlertControl() }
        }
    }
}

/** Delivery method (push or local) plus the Android permission and battery controls that affect it. */
@Suppress("LongMethod")
@Composable
internal fun NotificationDeliveryScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    proxyActiveOverride: Boolean? = null,
) {
    val context = LocalContext.current
    NotificationStateRefresh(appState)
    val permissionGranted = appState.localNotificationPermissionGranted
    val hasAccount = appState.activeAccountRef != null
    val capability = appState.notificationDelivery.observedNativePushCapabilityOrNull()
    val selectedMode = appState.notificationDeliveryMode()
    val proxyActive = rememberNotificationProxyActive(appState.runtimeGeneration, proxyActiveOverride)

    SettingsScaffold(title = stringResource(R.string.notification_delivery_battery), onBack = onBack) {
        SettingsList {
            if (!permissionGranted) {
                item { NotificationPermissionPrompt(appState) }
            }
            item(key = "search.NotificationDelivery.1") { SettingsSection(stringResource(R.string.delivery)) }
            item(key = "search.NotificationDelivery.2") {
                NotificationDeliverySelector(
                    selectedMode = selectedMode,
                    destination = SettingsDetail.NotificationDelivery,
                    capability = capability,
                    enabled = hasAccount && permissionGranted && !appState.notificationDeliveryModeBusy,
                    localStalled = appState.notificationDelivery.backgroundConnectionStalled,
                    onSelect = { mode -> appState.launchMutation { appState.setNotificationDeliveryMode(mode) } },
                )
            }
            if (selectedMode == NotificationDeliveryMode.Fcm && proxyActive) {
                item(key = "search.NotificationDelivery.proxy_hint") {
                    SettingsExplainer(
                        text = stringResource(R.string.notification_delivery_push_proxy_hint),
                        modifier = Modifier.testTag("notification-delivery.proxy-hint"),
                    )
                }
            }
            if (
                appState.pushStorageRecovery != PushStorageRecovery.Checking &&
                appState.pushStorageRecovery != PushStorageRecovery.Ready
            ) {
                item(key = "search.NotificationDelivery.3") {
                    PushStorageRecoveryControl(
                        state = appState.pushStorageRecovery,
                        busy = appState.pushStorageRecoveryBusy,
                        onRetry = { appState.launchMutation { appState.retryPushStorageRecovery() } },
                    )
                }
            }
            if (capability != null && !capability.isAvailable) {
                item(key = "search.NotificationDelivery.4") {
                    SettingsExplainer(stringResource(capability.subtitleResource()))
                }
            }
            item(key = "search.NotificationDelivery.5") {
                SettingsSection(stringResource(R.string.notification_android_controls))
            }
            item(key = "search.NotificationDelivery.6") {
                NotificationDevicePolicyGroup(
                    permissionGranted = permissionGranted,
                    batteryPolicy = appState.notificationBatteryPolicy,
                    onOpenNotificationSettings = { openAppNotificationSettings(context) },
                    onOpenBatterySettings = {
                        if (!openNotificationBatterySettings(context)) {
                            appState.present(R.string.toast_notification_settings_unavailable)
                        }
                    },
                )
            }
            item(key = "search.NotificationDelivery.7") {
                SettingsExplainer(stringResource(R.string.notification_device_policy_detail))
            }
        }
    }
}

/** Reads whether a required proxy is active off-main unless [override] is supplied by a test. */
@Composable
private fun rememberNotificationProxyActive(
    runtimeGeneration: Int,
    override: Boolean?,
): Boolean {
    val active by
        produceState(initialValue = override ?: false, runtimeGeneration, override) {
            value =
                override
                    ?: withContext(Dispatchers.IO) { AppNetworkPolicy.currentRoute() !is AppNetworkRoute.Direct }
        }
    return active
}

/**
 * One radio group: local delivery always exists and push delivery exists only when usable.
 * [localStalled] says on the local row that the chosen connection is not running (#6352).
 */
@Composable
internal fun NotificationDeliverySelector(
    selectedMode: NotificationDeliveryMode,
    capability: NativePushCapability?,
    enabled: Boolean,
    onSelect: (NotificationDeliveryMode) -> Unit,
    destination: Any? = null,
    localStalled: Boolean = false,
) {
    SettingsGroup(
        destination = destination,
        surface = "delivery-options",
        modifier =
            Modifier
                .selectableGroup()
                .padding(top = WhiteNoiseSpacing.Section)
                .testTag("notification-delivery.choices"),
    ) {
        if (capability?.isAvailable == true) {
            row("fcm") { rowContext ->
                SettingsChoice(
                    context = rowContext,
                    title = stringResource(R.string.notification_delivery_push),
                    subtitle = stringResource(R.string.notification_delivery_push_detail),
                    explanation = stringResource(R.string.explanation_notifications_push),
                    selected = selectedMode == NotificationDeliveryMode.Fcm,
                    enabled = enabled,
                    highlightSelected = false,
                    modifier = Modifier.testTag("notification-delivery.fcm"),
                    onClick = { onSelect(NotificationDeliveryMode.Fcm) },
                )
            }
        }
        row("local") { rowContext ->
            SettingsChoice(
                context = rowContext,
                title = stringResource(R.string.local_notifications),
                subtitle =
                    stringResource(
                        if (localStalled) {
                            R.string.notification_delivery_local_stalled
                        } else {
                            R.string.notification_delivery_local_detail
                        },
                    ),
                explanation = stringResource(R.string.explanation_notifications_local),
                selected = selectedMode == NotificationDeliveryMode.Local,
                enabled = enabled,
                highlightSelected = false,
                modifier = Modifier.testTag("notification-delivery.local"),
                onClick = { onSelect(NotificationDeliveryMode.Local) },
            )
        }
    }
}

/** Live Android permission and background-policy status with explicit user-requested settings actions. */
@Composable
private fun NotificationDevicePolicyGroup(
    permissionGranted: Boolean,
    batteryPolicy: NotificationBatteryPolicy,
    onOpenNotificationSettings: () -> Unit,
    onOpenBatterySettings: () -> Unit,
) {
    SettingsGroup {
        row("permission") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.notification_permission_status),
                subtitle =
                    stringResource(
                        if (permissionGranted) {
                            R.string.notification_permission_allowed
                        } else {
                            R.string.notification_permission_blocked
                        },
                    ),
                onClick = onOpenNotificationSettings,
                explanation = stringResource(R.string.explanation_privacy_notif_permission),
                leading = { SettingsLeadingIcon(R.drawable.ic_notifications_active) },
            )
        }
        row("battery") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.notification_battery_policy),
                subtitle = stringResource(batteryPolicy.subtitleResource()),
                onClick = onOpenBatterySettings,
                modifier = Modifier.testTag("notification-battery.settings"),
                explanation = stringResource(R.string.explanation_privacy_notif_battery),
                leading = { SettingsLeadingIcon(R.drawable.ic_battery_saver) },
            )
        }
    }
}

/** Maps the live platform policy to neutral, localized status copy. */
@StringRes
internal fun NotificationBatteryPolicy.subtitleResource(): Int =
    when (this) {
        NotificationBatteryPolicy.Optimized -> R.string.notification_battery_optimized
        NotificationBatteryPolicy.Unrestricted -> R.string.notification_battery_unrestricted
        NotificationBatteryPolicy.Restricted -> R.string.notification_battery_restricted
        NotificationBatteryPolicy.Unknown -> R.string.notification_battery_unknown
    }

/** Until Android allows notifications: a request action, or, once denied, a link into Android's settings. */
@Composable
private fun NotificationPermissionGroup(
    denied: Boolean,
    onRequest: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    SettingsGroup(modifier = Modifier.testTag("notifications.permission.group")) {
        if (denied) {
            row("blocked") { context ->
                SettingsLink(
                    context = context,
                    title = stringResource(R.string.notifications_are_off),
                    subtitle = stringResource(R.string.notifications_are_off_detail),
                    onClick = onOpenSettings,
                    leading = { SettingsLeadingIcon(R.drawable.ic_notifications_off) },
                    explanation = stringResource(R.string.explanation_privacy_notif_off),
                )
            }
        } else {
            row("allow") { context ->
                SettingsAction(
                    context = context,
                    title = stringResource(R.string.allow_notifications),
                    subtitle = stringResource(R.string.allow_notifications_detail),
                    onClick = onRequest,
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_notifications) },
                    explanation = stringResource(R.string.explanation_privacy_notif_allow),
                )
            }
        }
    }
}

/** Maps each native-push capability outcome to localized settings copy. */
@StringRes
internal fun NativePushCapability.subtitleResource(): Int =
    when (this) {
        NativePushCapability.MissingPushServerConfiguration -> R.string.native_push_missing_server_subtitle
        NativePushCapability.GooglePlayServicesUnavailable -> R.string.native_push_google_play_unavailable_subtitle
        NativePushCapability.FirebaseUnavailable -> R.string.native_push_firebase_unavailable_subtitle
        NativePushCapability.Available -> R.string.native_push_subtitle
    }

/** One link per Android notification channel; each opens that channel's system settings. */
@Composable
internal fun GlobalNotificationCategories(
    onOpenChannel: (NotificationChannelSpec) -> Unit,
    soundLabels: Map<NotificationChannelSpec, String> = emptyMap(),
    destination: Any? = null,
) {
    SettingsGroup(destination = destination, surface = "notification-categories") {
        NotificationChannelSpec.entries.filter { it != NotificationChannelSpec.USER_EVENT_SUMMARY }.forEach { channel ->
            row(channel.id) { context ->
                SettingsLink(
                    context = context,
                    title = notificationChannelTitle(channel),
                    value = soundLabels[channel],
                    onClick = { onOpenChannel(channel) },
                    modifier = Modifier.testTag("global-notification-category-${channel.id}"),
                    explanation = stringResource(R.string.explanation_privacy_notif_category),
                    leading = { SettingsLeadingIcon(notificationChannelIcon(channel)) },
                )
            }
        }
    }
}

/**
 * Opens Android's notification settings page for this app, falling back to the app's details page and then to the
 * unavailable notice, so a device without either page never crashes the screen.
 */
private fun openAppNotificationSettings(context: Context) {
    val trace = defaultConversationNotificationSettingsTrace
    launchNotificationSettingsIntent(context, appNotificationSettingsIntent(context), trace.clickReceived(), trace)
}

/** Explains retained push recovery work without exposing identity, tokens, exceptions, or a destructive reset. */
@Composable
internal fun PushStorageRecoveryControl(
    state: PushStorageRecovery,
    busy: Boolean,
    onRetry: () -> Unit,
) {
    val detail = state.detailResource() ?: return
    SettingsGroup {
        row("push-storage-recovery") { context ->
            SettingsAction(
                context = context,
                title = stringResource(R.string.retry),
                subtitle = stringResource(detail),
                enabled = !busy,
                onClick = onRetry,
                explanation = stringResource(R.string.explanation_privacy_notif_push_retry),
                leading = { SettingsLeadingIcon(R.drawable.ic_replay) },
            )
        }
    }
}

/** Keeps unreadable saved state, incomplete import, and unrecoverable historical cleanup distinct. */
@StringRes
private fun PushStorageRecovery.detailResource(): Int? =
    when (this) {
        PushStorageRecovery.Checking, PushStorageRecovery.Ready -> null
        PushStorageRecovery.StorageUnavailable -> R.string.notification_push_storage_unavailable
        PushStorageRecovery.LegacyImportPending -> R.string.notification_push_import_pending
        PushStorageRecovery.CleanupReconciliationRequired -> R.string.notification_push_cleanup_unknown
    }

/** The device-wide choice to keep message alerts silent while a podcast or audiobook plays (#1717). */
@Composable
internal fun SpokenAudioAlertControl() {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(SpokenAudioAlertPreferences.enabled(context)) }
    SpokenAudioAlertSwitch(
        checked = enabled,
        onCheckedChange = { value ->
            SpokenAudioAlertPreferences.setEnabled(context, value)
            enabled = value
        },
    )
}

/** One switch row; the caller owns the stored value. */
@Composable
internal fun SpokenAudioAlertSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    SettingsGroup {
        switchRow(
            "spoken-audio",
            R.string.notification_quiet_during_spoken_audio,
            checked,
            onCheckedChange,
            iconRes = R.drawable.ic_record_voice_over,
            explanationRes = R.string.explanation_appearance_spoken_audio_alert,
            subtitleRes = R.string.notification_quiet_during_spoken_audio_detail,
            modifier = Modifier.testTag("notification-quiet-spoken-audio"),
        )
    }
}
