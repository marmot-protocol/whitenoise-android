@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TtsAutoReadOverride
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.collapseLongMessagesInGroup
import dev.ipf.whitenoise.android.state.updateCollapseLongMessagesInGroup
import dev.ipf.whitenoise.android.translation.TranslationChatSettingsDialog
import dev.ipf.whitenoise.android.translation.TranslationOverride
import dev.ipf.whitenoise.android.translation.rememberTranslationPreferences
import dev.ipf.whitenoise.android.ui.common.PopupSourceActivation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold

internal const val CHAT_READING_LANGUAGE_SCREEN_TAG = "chat_reading_language.screen"
internal const val CHAT_READING_LANGUAGE_GROUP_TAG = "chat_reading_language.group"

/** Per-chat reading, read-aloud and automatic translation settings for this device. */
@Composable
internal fun ChatReadingLanguageScreen(
    inputs: GroupDetailsOverviewInputs,
    onBack: () -> Unit,
) {
    val appState = inputs.sheets.appState
    val controller = inputs.sheets.controller
    val pickers = inputs.pickers
    val collapseLongMessages = appState.collapseLongMessagesInGroup(controller.group.groupIdHex)
    val translationLabel = chatTranslationOverrideLabel(controller.boundAccountRef, controller.group.groupIdHex)
    var showAutoReadPicker by pickers.showAutoReadPickerState
    var showTranslationPicker by pickers.showTranslationPickerState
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
                    if (controller.boundAccountRef != null) {
                        translationRow(translationLabel) { showTranslationPicker = true }
                    }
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
    accountRef: String?,
    groupIdHex: String,
    pickers: GroupDetailsPickerInputs,
): String {
    val collapseLong = appState.collapseLongMessagesInGroup(groupIdHex)
    val translationOverride = rememberChatTranslationOverride(accountRef, groupIdHex)
    val active =
        buildList {
            if (collapseLong) add(stringResource(R.string.chat_reading_collapse_on))
            if (appState.ttsDiscoveryComplete && appState.ttsCanOfferPlayback && pickers.autoReadOverride != null) {
                add(pickers.autoReadSettingLabel)
            }
            when (translationOverride) {
                TranslationOverride.ON -> add(stringResource(R.string.chat_reading_translate_on))
                TranslationOverride.OFF -> add(stringResource(R.string.chat_reading_translate_off))
                TranslationOverride.INHERIT, null -> Unit
            }
        }
    return if (active.isEmpty()) stringResource(R.string.chat_reading_default) else active.joinToString(", ")
}

private fun SettingsGroupScope.collapseLongMessagesRow(
    appState: WhiteNoiseAppState,
    groupIdHex: String,
    checked: Boolean,
) {
    switchRow(
        "collapse_long_messages",
        R.string.collapse_long_messages,
        checked,
        { appState.updateCollapseLongMessagesInGroup(groupIdHex, it) },
        iconRes = R.drawable.ic_wrap_text,
        subtitleRes = R.string.collapse_long_messages_subtitle,
    )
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

private fun SettingsGroupScope.translationRow(
    value: String?,
    onOpenPicker: () -> Unit,
) {
    linkRow(
        "translation",
        R.string.translation_automatic,
        onOpenPicker,
        iconRes = R.drawable.ic_translate,
        value = { value },
    )
}

@Composable
private fun ChatReadingLanguageDialogs(
    appState: WhiteNoiseAppState,
    controller: ConversationController,
    pickers: GroupDetailsPickerInputs,
) {
    val accountRef = controller.boundAccountRef
    val autoReadPopupSource by pickers.autoReadPopupSourceState
    var showAutoReadPicker by pickers.showAutoReadPickerState
    var showTranslationPicker by pickers.showTranslationPickerState
    if (showTranslationPicker && accountRef != null) {
        TranslationChatSettingsDialog(
            account = accountRef,
            group = controller.group.groupIdHex,
            onDismiss = { showTranslationPicker = false },
            ownerCurrent = { appState.activeAccountRef == accountRef && !appState.appLock.screenVisible },
        )
    }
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

@Composable
private fun rememberChatTranslationOverride(
    accountRef: String?,
    groupIdHex: String,
): TranslationOverride? {
    accountRef ?: return null
    val preferences = rememberTranslationPreferences()
    val revision by preferences.changes.collectAsState()
    return remember(revision, accountRef, groupIdHex) { preferences.override(accountRef, groupIdHex) }
}

@Composable
private fun chatTranslationOverrideLabel(
    accountRef: String?,
    groupIdHex: String,
): String? =
    rememberChatTranslationOverride(accountRef, groupIdHex)?.let {
        stringResource(translationOverrideLabelRes(it))
    }

private fun translationOverrideLabelRes(override: TranslationOverride): Int =
    when (override) {
        TranslationOverride.INHERIT -> R.string.translation_inherit
        TranslationOverride.ON -> R.string.translation_on
        TranslationOverride.OFF -> R.string.translation_off
    }

/** The per-chat read-aloud choice as the prototype's choice dialog: pick a row, or Cancel. */
@Suppress("FunctionNaming")
@Composable
internal fun TtsAutoReadPickerDialog(
    globalDefaultEnabled: Boolean,
    selectedOverride: TtsAutoReadOverride?,
    onDismiss: () -> Unit,
    onSelect: (TtsAutoReadOverride?) -> Unit,
    source: PopupSourceActivation? = null,
) {
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        source = source,
        title = { Text(stringResource(R.string.tts_auto_read_title)) },
        text = {
            TtsAutoReadPickerContent(
                globalDefaultEnabled = globalDefaultEnabled,
                selectedOverride = selectedOverride,
                enabled = acceptsInput,
                onSelect = { override ->
                    close {
                        onSelect(override)
                        onDismiss()
                    }
                },
            )
        },
        confirmButton = {
            TextButton(onClick = dismiss, enabled = acceptsInput) { Text(stringResource(R.string.cancel)) }
        },
    )
}
