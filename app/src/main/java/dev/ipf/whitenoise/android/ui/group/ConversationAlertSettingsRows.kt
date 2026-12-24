@file:Suppress("FunctionNaming") // Compose UI entry points intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.group

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.ConversationNotificationChannels
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.state.ChatNotifyMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationAlertPreferences
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Binary alert choices, with the same controls for direct and group conversations. */
@Composable
internal fun ConversationAlertControls(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
    isDm: Boolean,
    legacyMode: ChatNotifyMode,
    isMuted: Boolean,
    blockedChannels: Set<NotificationChannelSpec>,
) {
    val preferences = appState.conversationAlertPreferences
    val state by preferences.state.collectAsStateWithLifecycle()
    val accountRef = appState.activeAccountRef
    var saving by remember(accountRef, groupIdHex) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val channels =
        listOf(
            ConversationNotificationChannels.primaryMessageParent(isDm),
            NotificationChannelSpec.MENTIONS,
            NotificationChannelSpec.REACTIONS,
        )
    ConversationAlertSettingsRows(
        settings =
            channels.map { channel ->
                val choice =
                    remember(state, accountRef, groupIdHex, channel) {
                        accountRef?.let { preferences.choice(it, groupIdHex, channel) }
                    }
                ConversationAlertSetting(
                    channel,
                    choice ?: (channel == NotificationChannelSpec.MENTIONS || legacyMode == ChatNotifyMode.ALL),
                    alertStoppedLabel(channel, blockedChannels, isMuted),
                )
            },
        busy = saving || accountRef == null,
        onChange = { channel, enabled ->
            if (accountRef != null && !saving) {
                saving = true
                scope.launch {
                    val saved =
                        withContext(Dispatchers.IO) {
                            preferences.setEnabled(accountRef, groupIdHex, channel, enabled)
                        }
                    saving = false
                    if (!saved && appState.activeAccountRef == accountRef) {
                        appState.present(R.string.toast_notification_scope_update_failed)
                    }
                }
            }
        },
    )
}

/** Binary rows contain presentation only; their caller owns persistence. */
@Composable
internal fun ConversationAlertSettingsRows(
    settings: List<ConversationAlertSetting>,
    busy: Boolean,
    onChange: (NotificationChannelSpec, Boolean) -> Unit,
) {
    SettingsGroup {
        settings.forEach { setting ->
            row(setting.channel.id) { context ->
                SettingsSwitch(
                    context = context,
                    title = notificationChannelTitle(setting.channel),
                    checked = setting.enabled,
                    enabled = !busy,
                    modifier = Modifier.testTag("conversation-alert-${setting.channel.id}"),
                    onCheckedChange = { onChange(setting.channel, it) },
                    subtitle = stringResource(setting.stoppedLabel ?: R.string.notification_alerts_on_device),
                    explanation = stringResource(R.string.explanation_privacy_conversation_alert),
                    leading = { SettingsLeadingIcon(notificationChannelIcon(setting.channel)) },
                )
            }
        }
    }
}

/** Do not advertise a legacy All/Only-mentions summary after independent choices were made. */
@Composable
internal fun conversationNotificationSummary(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
    legacyMode: ChatNotifyMode,
): String? {
    val preferences = appState.conversationAlertPreferences
    val state by preferences.state.collectAsStateWithLifecycle()
    val accountRef = appState.activeAccountRef
    val hasChoices =
        remember(state, accountRef, groupIdHex) {
            accountRef != null &&
                ConversationAlertPreferences.supportedChannels.any {
                    preferences.choice(accountRef, groupIdHex, it) != null
                }
        }
    return when {
        legacyMode == ChatNotifyMode.NONE ->
            stringResource(
                if (accountRef?.let { preferences.choice(it, groupIdHex, NotificationChannelSpec.MENTIONS) } == false) {
                    R.string.notify_nothing
                } else {
                    R.string.notify_nothing_while_muted
                },
            )
        hasChoices -> null
        else -> notificationModeLabel(legacyMode)
    }
}

/** What keeps every alert in [channel] from a chat right now, or null: Android blocks it, or the chat is muted. */
@StringRes
internal fun alertStoppedLabel(
    channel: NotificationChannelSpec,
    blockedChannels: Set<NotificationChannelSpec>,
    isMuted: Boolean,
): Int? =
    when {
        channel in blockedChannels -> R.string.notification_system_blocked
        isMuted -> R.string.notification_alert_paused
        else -> null
    }

/** One alert switch; [stoppedLabel] says why it cannot alert at the moment, from [alertStoppedLabel]. */
internal data class ConversationAlertSetting(
    val channel: NotificationChannelSpec,
    val enabled: Boolean,
    @StringRes val stoppedLabel: Int? = null,
)
