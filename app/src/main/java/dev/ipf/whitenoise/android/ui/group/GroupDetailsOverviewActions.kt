package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatLink
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.updateCollapseLongMessagesInGroup
import dev.ipf.whitenoise.android.state.updateMessageRetention
import dev.ipf.whitenoise.android.ui.conversation.agent.agentActivityDetailsRow
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsSection
import dev.ipf.whitenoise.android.ui.settings.SettingsSwitch
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import dev.ipf.whitenoise.android.ui.testing.performanceTestTag

/** The overview's chat actions group with its read-aloud, translation and disappearing-timer pickers. */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod", "ComposableNaming")
@Composable
@NonRestartableComposable
internal fun GroupDetailsOverviewActions(
    inputs: GroupDetailsOverviewInputs,
    actions: GroupDetailsActions,
    collapseLongMessages: Boolean,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val subScreens = inputs.sheets.subScreens
    val conversationTitle = inputs.sheets.conversationTitle
    val isDm = inputs.sheets.isDm
    val mutationsBlocked = inputs.sheets.review.mutationsBlocked
    val canEdit = inputs.canEdit
    val readOnlyInvite = inputs.readOnlyInvite
    val conversationNotifyMode = inputs.conversationNotifyMode
    val ownIdentity = inputs.ownIdentity
    val clipboard = inputs.clipboard
    val onOpenActivity = inputs.onOpenActivity
    val activityTitle = inputs.activityTitle
    val ttsAutoReadPrefs = inputs.pickers.ttsAutoReadPrefs
    val autoReadOverride = inputs.pickers.autoReadOverride
    val autoReadPopupSource by inputs.pickers.autoReadPopupSourceState
    var showAutoReadPicker by inputs.pickers.showAutoReadPickerState
    var showTranslationPicker by inputs.pickers.showTranslationPickerState
    var showDisappearingPicker by inputs.pickers.showDisappearingPickerState
    LaunchedEffect(appState) { appState.refreshTtsAvailability(ifNeeded = true) }
    SettingsSection(stringResource(if (isDm) R.string.chat_actions else R.string.advanced))
    SettingsGroup(modifier = Modifier.testTag("chat_info.actions")) {
        row("pin_shortcut") { rowContext ->
            PinConversationAction(
                rowContext,
                appState,
                controller,
                conversationTitle,
            )
        }
        // A chat link only opens for people already in the chat;
        // a DM shares its profile link instead (#3658).
        if (!isDm && !readOnlyInvite) {
            row("copy_chat_link") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.copy_chat_link),
                    subtitle = stringResource(R.string.copy_chat_link_subtitle),
                    explanation = stringResource(R.string.explanation_chat_info_copy_chat_link),
                    onClick = {
                        clipboard.copy(ChatLink.uri(controller.group.groupIdHex))
                    },
                    leading = { SettingsLeadingIcon(R.drawable.ic_link) },
                )
            }
        }
        row("collapse_long_messages") { rowContext ->
            SettingsSwitch(
                context = rowContext,
                title = stringResource(R.string.collapse_long_messages),
                checked = collapseLongMessages,
                onCheckedChange = {
                    appState.updateCollapseLongMessagesInGroup(controller.group.groupIdHex, it)
                },
                subtitle = stringResource(R.string.collapse_long_messages_subtitle),
                leading = { SettingsLeadingIcon(R.drawable.ic_wrap_text) },
            )
        }
        autoReadRow(appState, inputs.pickers) { showAutoReadPicker = true }
        if (controller.boundAccountRef != null) {
            row("translation") { rowContext ->
                SettingsLink(
                    context = rowContext,
                    title = stringResource(R.string.translation_automatic),
                    leading = {
                        SettingsLeadingIcon(R.drawable.ic_translate)
                    },
                    onClick = { showTranslationPicker = true },
                )
            }
        }
        row("notifications") { rowContext ->
            SettingsLink(
                context = rowContext,
                title = stringResource(R.string.sounds_and_notifications),
                routeKey = "notifications",
                onClick = { subScreens.open(ChatDetailsDestination.NotificationSettings) },
                modifier = Modifier.performanceTestTag(PerformanceTestTags.GROUP_NOTIFICATION_SETTINGS),
                value =
                    conversationNotificationSummary(
                        appState,
                        controller.group.groupIdHex,
                        conversationNotifyMode,
                    ),
                leading = { SettingsLeadingIcon(R.drawable.ic_settings_notifications) },
            )
        }
        if (onOpenActivity != null) agentActivityDetailsRow(activityTitle, onOpenActivity)
        row("bubble_colors") { rowContext ->
            SettingsLink(
                context = rowContext,
                title = stringResource(R.string.chat_bubble_colors),
                routeKey = "bubble-colors",
                onClick = { subScreens.open(ChatDetailsDestination.BubbleColors) },
                leading = { SettingsLeadingIcon(R.drawable.ic_palette) },
            )
        }
    }

    if (showTranslationPicker) {
        controller.boundAccountRef?.let { account ->
            dev.ipf.whitenoise.android.translation.TranslationChatSettingsDialog(
                account,
                controller.group.groupIdHex,
                { showTranslationPicker = false },
                ownerCurrent = {
                    appState.activeAccountRef == account && !appState.appLock.screenVisible
                },
            )
        }
    }
    if (showAutoReadPicker) {
        TtsAutoReadPickerDialog(
            source = autoReadPopupSource,
            globalDefaultEnabled = ttsAutoReadPrefs.globalDefaultEnabled,
            selectedOverride = autoReadOverride,
            onDismiss = { showAutoReadPicker = false },
            onSelect = { override ->
                appState.setConversationAutoReadOverride(controller.group.groupIdHex, override)
            },
        )
    }

    DisappearingTimerEditor(
        open = showDisappearingPicker,
        currentSecs = controller.group.disappearingMessageSecs,
        editable = disappearingTimerEditable(canEdit, mutationsBlocked),
        identity = ownIdentity,
        resetKeys = arrayOf(controller, appState.activeAccountRef, appState.runtimeGeneration),
        onDismiss = { showDisappearingPicker = false },
        onApply = { secs ->
            actions.runMutation(
                action = GroupMutationAction.DisappearingMessages,
                mutation = { controller.updateMessageRetention(secs.toULong()) },
            )
        },
    )
}

/** Adds the per-chat auto-read row once speech discovery confirms a usable engine. */
private fun SettingsGroupScope.autoReadRow(
    appState: WhiteNoiseAppState,
    pickers: GroupDetailsPickerInputs,
    onOpenPicker: () -> Unit,
) {
    if (appState.ttsDiscoveryComplete && appState.ttsCanOfferPlayback) {
        row("auto_read") { rowContext ->
            var autoReadPopupSource by pickers.autoReadPopupSourceState
            TtsAutoReadGroupActionRow(
                context = rowContext,
                title = stringResource(R.string.tts_auto_read_title),
                provenanceLabel = pickers.autoReadSettingLabel,
                sourceOwner = pickers.autoReadPopupOwner,
                onSourceActivated = { autoReadPopupSource = it },
                sourceActivation = autoReadPopupSource,
                onClick = onOpenPicker,
            )
        }
    }
}
