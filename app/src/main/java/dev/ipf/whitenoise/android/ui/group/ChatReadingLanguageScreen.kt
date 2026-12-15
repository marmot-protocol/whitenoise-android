@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.collapseLongMessagesInGroup
import dev.ipf.whitenoise.android.state.updateCollapseLongMessagesInGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSwitch

internal const val CHAT_READING_LANGUAGE_SCREEN_TAG = "chat_reading_language.screen"
internal const val CHAT_READING_LANGUAGE_GROUP_TAG = "chat_reading_language.group"

/** Per-chat reading and read-aloud settings for this device. */
@Composable
internal fun ChatReadingLanguageScreen(
    inputs: GroupDetailsOverviewInputs,
    onBack: () -> Unit,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val pickers = inputs.pickers
    val collapseLongMessages = appState.collapseLongMessagesInGroup(controller.group.groupIdHex)
    var showAutoReadPicker by pickers.showAutoReadPickerState
    LaunchedEffect(appState) { appState.refreshTtsAvailability(ifNeeded = true) }
    SettingsScaffold(
        title = stringResource(R.string.chat_reading_and_language),
        onBack = onBack,
        modifier = Modifier.testTag(CHAT_READING_LANGUAGE_SCREEN_TAG),
    ) {
        SettingsList {
            item(key = "reading_group") {
                SettingsGroup(
                    modifier = Modifier.testTag(CHAT_READING_LANGUAGE_GROUP_TAG),
                    destination = "reading-language",
                    surface = "reading-controls",
                ) {
                    collapseLongMessagesRow(appState, controller.group.groupIdHex, collapseLongMessages)
                    autoReadRow(appState, pickers) { showAutoReadPicker = true }
                }
            }
        }
    }
    ChatReadingLanguageDialogs(appState, controller, pickers)
}

/** Concise status summary for the Reading & language hub row on chat details. */
@Composable
internal fun chatReadingLanguageSummary(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
    pickers: GroupDetailsPickerInputs,
): String {
    val collapseLong = appState.collapseLongMessagesInGroup(groupIdHex)
    val active =
        buildList {
            if (collapseLong) add(stringResource(R.string.chat_reading_collapse_on))
            if (appState.ttsDiscoveryComplete && appState.ttsCanOfferPlayback && pickers.autoReadOverride != null) {
                add(pickers.autoReadSettingLabel)
            }
        }
    return if (active.isEmpty()) stringResource(R.string.chat_reading_default) else active.joinToString(", ")
}

private fun SettingsGroupScope.collapseLongMessagesRow(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
    checked: Boolean,
) {
    row("collapse_long_messages") { rowContext ->
        SettingsSwitch(
            context = rowContext,
            title = stringResource(R.string.collapse_long_messages),
            checked = checked,
            onCheckedChange = { appState.updateCollapseLongMessagesInGroup(groupIdHex, it) },
            subtitle = stringResource(R.string.collapse_long_messages_subtitle),
            leading = { SettingsLeadingIcon(R.drawable.ic_wrap_text) },
        )
    }
}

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

@Composable
private fun ChatReadingLanguageDialogs(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    pickers: GroupDetailsPickerInputs,
) {
    val autoReadPopupSource by pickers.autoReadPopupSourceState
    var showAutoReadPicker by pickers.showAutoReadPickerState
    if (showAutoReadPicker) {
        TtsAutoReadPickerDialog(
            source = autoReadPopupSource,
            globalDefaultEnabled = pickers.ttsAutoReadPrefs.globalDefaultEnabled,
            selectedOverride = pickers.autoReadOverride,
            onDismiss = { showAutoReadPicker = false },
            onSelect = { override -> appState.setConversationAutoReadOverride(controller.group.groupIdHex, override) },
        )
    }
}
