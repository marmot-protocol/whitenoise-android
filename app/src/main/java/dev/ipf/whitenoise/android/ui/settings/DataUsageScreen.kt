@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType
import dev.ipf.whitenoise.android.state.MediaQuality
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.lowDataMode
import dev.ipf.whitenoise.android.state.savedMediaQuality
import dev.ipf.whitenoise.android.state.updateLowDataMode
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogToggleRow
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal val MediaQuality.labelRes: Int
    @StringRes
    get() =
        when (this) {
            MediaQuality.Low -> R.string.media_quality_low
            MediaQuality.Standard -> R.string.media_quality_standard
            MediaQuality.High -> R.string.media_quality_high
            MediaQuality.Original -> R.string.media_quality_original
        }

internal val MediaQuality.subtitleRes: Int
    @StringRes
    get() =
        when (this) {
            MediaQuality.Low -> R.string.media_quality_low_subtitle
            MediaQuality.Standard -> R.string.media_quality_standard_subtitle
            MediaQuality.High -> R.string.media_quality_high_subtitle
            MediaQuality.Original -> R.string.media_quality_original_subtitle
        }

/** The prototype's media order: photos, videos, audio, then files. */
private val DownloadMediaOrder =
    listOf(
        MediaAutoDownloadType.Image,
        MediaAutoDownloadType.Video,
        MediaAutoDownloadType.Audio,
        MediaAutoDownloadType.Document,
    )

private val MediaAutoDownloadType.iconRes: Int
    @DrawableRes get() =
        when (this) {
            MediaAutoDownloadType.Image -> R.drawable.ic_image
            MediaAutoDownloadType.Audio -> R.drawable.ic_voice_note
            MediaAutoDownloadType.Video -> R.drawable.ic_videocam
            MediaAutoDownloadType.Document -> R.drawable.ic_description
        }

/**
 * Data Usage: the Manage storage entry, one row per media type listing the networks that may download it (a dialog
 * of switches that write the account's matrix immediately, M105), Reset download settings, the automatic download
 * queue's Stop/Restart action with its confirmation, the sent-media quality choice, and Erase all app data.
 */
@Suppress("CyclomaticComplexMethod", "LongMethod")
@Composable
internal fun DataUsageScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenManageStorage: () -> Unit = {},
    onOpenHistoryBackups: () -> Unit = {},
    onOpenTrustedPeople: () -> Unit = {},
) {
    var picker by rememberSaveable { mutableStateOf<MediaAutoDownloadType?>(null) }
    var qualityPicker by rememberSaveable { mutableStateOf(false) }
    var stopConfirmation by rememberSaveable { mutableStateOf(false) }
    val eraseAll = remember { EraseAllAppDataUiState() }
    val consentSaves = rememberConsentSaves(appState.mutationsScope)
    val matrix = appState.mediaAutoDownloadMatrix
    val lowDataMode = appState.lowDataMode
    val paused = appState.automaticAttachmentDownloadsPaused()
    val networkLabels = MediaAutoDownloadNetwork.entries.associateWith { stringResource(it.labelRes) }
    val qualityLabels = MediaQuality.entries.associateWith { stringResource(it.labelRes) }
    val qualityDetails = MediaQuality.entries.associateWith { stringResource(it.subtitleRes) }
    SettingsScaffold(title = stringResource(R.string.data_usage_title), onBack = onBack) {
        SettingsList {
            item(key = "search.DataUsage.10") {
                SettingsGroup(
                    modifier = Modifier.testTag("data_usage.storage"),
                    destination = SettingsDetail.Data,
                    surface = "data-storage",
                ) {
                    row("history_backups") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.history_backups),
                            routeKey = SettingsDetail.HistoryBackups,
                            explanation = stringResource(R.string.explanation_organize_hub_history_backups),
                            onClick = onOpenHistoryBackups,
                            leading = { SettingsLeadingIcon(R.drawable.ic_history) },
                        )
                    }
                    row("manage_storage") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.manage_storage_title),
                            subtitle = stringResource(R.string.manage_storage_entry_subtitle),
                            routeKey = SettingsDetail.ManageStorage,
                            onClick = onOpenManageStorage,
                            modifier = Modifier.testTag("data_usage.manage_storage"),
                            explanation = stringResource(R.string.explanation_privacy_data_manage_storage),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_hard_drive) },
                        )
                    }
                }
            }
            item(key = "search.DataUsage.1") { SettingsSection(stringResource(R.string.download_automatic)) }
            item(key = "search.DataUsage.2") {
                SettingsGroup(modifier = Modifier.testTag("data_usage.downloads.group")) {
                    DownloadMediaOrder.forEach { type ->
                        row(type.preferenceKey) { context ->
                            val allowed = MediaAutoDownloadNetwork.entries.filter { matrix.isEnabled(type, it) }
                            SettingsLink(
                                context = context,
                                title = stringResource(type.labelRes),
                                onClick = { picker = type },
                                value =
                                    allowed
                                        .map(networkLabels::getValue)
                                        .joinToString()
                                        .ifEmpty { stringResource(R.string.download_never) },
                                explanation = stringResource(R.string.explanation_privacy_data_media_type),
                                leading = { SettingsLeadingIcon(type.iconRes) },
                            )
                        }
                    }
                    row("reset") { context ->
                        SettingsAction(
                            context = context,
                            title = stringResource(R.string.download_reset),
                            onClick = { resetMediaAutoDownload(appState) },
                            subtitle = stringResource(R.string.download_reset_help),
                            enabled = matrix != MediaAutoDownloadMatrix.DEFAULT,
                            explanation = stringResource(R.string.explanation_privacy_data_reset),
                            leading = { SettingsLeadingIcon(R.drawable.ic_settings_backup_restore) },
                        )
                    }
                }
            }
            item(key = "search.DataUsage.4") { SettingsSection(stringResource(R.string.download_queue)) }
            item(key = "search.DataUsage.5") {
                SettingsGroup(modifier = Modifier.testTag("data_usage.queue")) {
                    row("queue") { context ->
                        DataUsageQueueRow(
                            context = context,
                            lowDataMode = lowDataMode,
                            paused = paused,
                            onAction = {
                                if (paused) appState.restartAutomaticAttachmentDownloads() else stopConfirmation = true
                            },
                        )
                    }
                }
            }
            item(key = "search.DataUsage.13") {
                DataUsageTrustedPeopleGroup(appState = appState, onOpenTrustedPeople = onOpenTrustedPeople)
            }
            item(key = "search.DataUsage.6") { SettingsSection(stringResource(R.string.download_sent_media)) }
            item(key = "search.DataUsage.7") {
                SettingsGroup(modifier = Modifier.testTag("data_usage.sent_media.group")) {
                    row("quality") { context ->
                        DataUsageQualityRow(
                            context = context,
                            lowDataMode = lowDataMode,
                            qualityValue = qualityLabels.getValue(appState.mediaQuality),
                            onClick = { qualityPicker = true },
                        )
                    }
                }
            }
            item(key = "search.DataUsage.9") {
                DataUsageRemoteMediaPreviewsGroup(appState = appState, saves = consentSaves)
            }
            item(key = "search.DataUsage.12") {
                DataUsageLowDataModeGroup(lowDataMode = lowDataMode, onToggle = appState::updateLowDataMode)
            }
            item(key = "search.DataUsage.11") {
                SettingsGroup {
                    row("erase_all_app_data") { context ->
                        EraseAllAppDataAction(
                            context = context,
                            enabled = appState.canStartEraseAllAppData,
                            onClick = { if (appState.canStartEraseAllAppData) eraseAll.open() },
                        )
                    }
                }
            }
        }
    }
    EraseAllAppDataFlow(eraseAll, rememberEraseAllAppDataStart(appState))
    DataUsageDialogs(
        appState = appState,
        matrix = matrix,
        qualityLabels = qualityLabels,
        qualityDetails = qualityDetails,
        picker = picker,
        qualityPicker = qualityPicker,
        stopConfirmation = stopConfirmation,
        onDismissPicker = { picker = null },
        onDismissQuality = { qualityPicker = false },
        onDismissStop = { stopConfirmation = false },
    )
}

@Composable
@Suppress("LongParameterList")
private fun DataUsageDialogs(
    appState: WhiteNoiseAppState,
    matrix: MediaAutoDownloadMatrix,
    qualityLabels: Map<MediaQuality, String>,
    qualityDetails: Map<MediaQuality, String>,
    picker: MediaAutoDownloadType?,
    qualityPicker: Boolean,
    stopConfirmation: Boolean,
    onDismissPicker: () -> Unit,
    onDismissQuality: () -> Unit,
    onDismissStop: () -> Unit,
) {
    picker?.let { type ->
        WhiteNoiseAlertDialog(
            onDismissRequest = onDismissPicker,
            title = { Text(stringResource(type.labelRes)) },
            text = {
                Column(Modifier.fadingVerticalScroll(rememberScrollState()).testTag("download.network.options")) {
                    DownloadNetworkOptions(
                        networks = MediaAutoDownloadNetwork.entries.filter { matrix.isEnabled(type, it) }.toSet(),
                        onChange = { network, enabled -> appState.setMediaAutoDownload(type, network, enabled) },
                    )
                    Text(
                        stringResource(R.string.download_rules_help),
                        modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = onDismissPicker) { Text(stringResource(R.string.download_done)) }
            },
        )
    }
    if (qualityPicker) {
        ChoiceDialog(
            title = stringResource(R.string.download_quality),
            values = MediaQuality.entries,
            selected = appState.savedMediaQuality(),
            label = qualityLabels::getValue,
            onDismiss = onDismissQuality,
            onSelect = {
                appState.updateMediaQuality(it)
                onDismissQuality()
            },
            subtitle = qualityDetails::getValue,
        )
    }
    if (stopConfirmation) {
        DataUsageStopConfirmationDialog(appState = appState, onDismiss = onDismissStop)
    }
}

/** One switch per network condition; each change is one validated write to the account's matrix. */
@Composable
internal fun DownloadNetworkOptions(
    networks: Set<MediaAutoDownloadNetwork>,
    enabled: Boolean = true,
    onChange: (MediaAutoDownloadNetwork, Boolean) -> Unit,
) {
    MediaAutoDownloadNetwork.entries.forEach { network ->
        DownloadSwitch(
            title = stringResource(network.labelRes),
            checked = network in networks,
            tag = "download.network.${network.name}",
            enabled = enabled,
            explanation = stringResource(R.string.explanation_data_usage_download_switch),
            onChange = { onChange(network, it) },
        )
    }
}

/** A dialog switch row on the shared [WhiteNoiseDialogToggleRow]: the whole row toggles and carries the switch role. */
@Composable
internal fun DownloadSwitch(
    title: String,
    checked: Boolean,
    tag: String,
    enabled: Boolean = true,
    explanation: String? = null,
    onChange: (Boolean) -> Unit,
) {
    WhiteNoiseDialogToggleRow(
        title = title,
        checked = checked,
        onCheckedChange = onChange,
        modifier = Modifier.testTag(tag),
        enabled = enabled,
        explanation = explanation,
    )
}

/** Every cell back to the shipped default; unchanged cells are not rewritten. */
private fun resetMediaAutoDownload(appState: WhiteNoiseAppState) {
    MediaAutoDownloadType.entries.forEach { type ->
        MediaAutoDownloadNetwork.entries.forEach { network ->
            appState.setMediaAutoDownload(type, network, MediaAutoDownloadMatrix.DEFAULT.isEnabled(type, network))
        }
    }
}

/** Dedicated Low-data mode switch group shown at the top of Data Usage settings. */
@Composable
private fun DataUsageLowDataModeGroup(
    lowDataMode: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    SettingsGroup(modifier = Modifier.testTag("data_usage.low_data_mode.group")) {
        row("low_data_mode") { context ->
            SettingsSwitch(
                context = context,
                title = stringResource(R.string.low_data_mode_title),
                subtitle = stringResource(R.string.low_data_mode_subtitle),
                checked = lowDataMode,
                modifier = Modifier.testTag("data_usage.low_data_mode"),
                explanation = stringResource(R.string.explanation_privacy_data_low_data_mode),
                onCheckedChange = onToggle,
                leading = { SettingsLeadingIcon(R.drawable.ic_settings_cell_tower) },
            )
        }
    }
}

/** Automatic download queue action row, showing Low-data mode pause state when overridden. */
@Composable
private fun DataUsageQueueRow(
    context: SettingsRowContext,
    lowDataMode: Boolean,
    paused: Boolean,
    onAction: () -> Unit,
) {
    SettingsAction(
        context = context,
        title = stringResource(if (paused) R.string.download_restart else R.string.download_stop),
        onClick = onAction,
        modifier = Modifier.testTag("data_usage.queue.action"),
        enabled = !lowDataMode,
        subtitle =
            stringResource(
                when {
                    lowDataMode -> R.string.low_data_mode_downloads_paused
                    paused -> R.string.download_paused
                    else -> R.string.download_enabled
                },
            ),
        explanation =
            stringResource(
                if (paused) {
                    R.string.explanation_privacy_data_queue_restart
                } else {
                    R.string.explanation_privacy_data_queue_stop
                },
            ),
        leading = { SettingsLeadingIcon(R.drawable.ic_restart_alt) },
    )
}

/** Sent-media quality row, reflecting the Low-data mode ceiling while preserving the saved choice. */
@Composable
private fun DataUsageQualityRow(
    context: SettingsRowContext,
    lowDataMode: Boolean,
    qualityValue: String,
    onClick: () -> Unit,
) {
    SettingsLink(
        context = context,
        title = stringResource(R.string.download_quality),
        subtitle = if (lowDataMode) stringResource(R.string.low_data_mode_quality_capped) else null,
        onClick = onClick,
        enabled = !lowDataMode,
        value = qualityValue,
        explanation =
            stringResource(R.string.explanation_privacy_data_quality) + "\n\n" +
                stringResource(R.string.media_quality_footer) + "\n\n" +
                stringResource(R.string.download_quality_help),
        leading = { SettingsLeadingIcon(R.drawable.ic_high_quality) },
    )
}

/** Per-account opt-in toggles for remote inline previews and remote GIPHY loading. */
@Composable
private fun DataUsageRemoteMediaPreviewsGroup(
    appState: WhiteNoiseAppState,
    saves: ConsentSaves,
) {
    val previewPreferences = appState.publicJpegPreviewPreferences
    val previewChoices by previewPreferences.state.collectAsStateWithLifecycle()
    val previewSaving by previewPreferences.savingAccounts.collectAsStateWithLifecycle()
    val remoteGiphyPreferences = appState.remoteGiphyAutoLoadPreferences
    val remoteGiphyChoices by remoteGiphyPreferences.state.collectAsStateWithLifecycle()
    val remoteGiphySaving by remoteGiphyPreferences.savingAccounts.collectAsStateWithLifecycle()
    val previewAccount = appState.activeAccountRef
    val previewAccountId = appState.accounts.firstOrNull { it.label == previewAccount }?.accountIdHex
    SettingsGroup {
        row("public_jpeg_previews") { context ->
            DataUsageRemoteToggleRow(
                context = context,
                appState = appState,
                saves = saves,
                accountRef = previewAccount,
                accountId = previewAccountId,
                title = stringResource(R.string.public_jpeg_previews_title),
                subtitle = stringResource(R.string.public_jpeg_previews_privacy),
                explanation = stringResource(R.string.explanation_privacy_data_jpeg_previews),
                iconRes = R.drawable.ic_imagesmode,
                testTag = "data_usage.public_jpeg_previews",
                checked = previewChoices[previewAccountId] == true,
                savingFromStore = previewAccountId != null && previewAccountId in previewSaving,
                isStoreSaving = { it in previewPreferences.savingAccounts.value },
                onBeforeDisable = { accountId ->
                    previewPreferences.revoke(accountId)
                    appState.publicJpegPreviewLoader.clearPixels(accountId)
                },
                onSave = previewPreferences::setEnabled,
            )
        }
        row("remote_giphy_auto_load") { context ->
            DataUsageRemoteToggleRow(
                context = context,
                appState = appState,
                saves = saves,
                accountRef = previewAccount,
                accountId = previewAccountId,
                title = stringResource(R.string.remote_giphy_auto_load_title),
                subtitle = stringResource(R.string.remote_giphy_auto_load_privacy),
                explanation = stringResource(R.string.explanation_privacy_data_remote_giphy),
                iconRes = R.drawable.ic_gif,
                testTag = "data_usage.remote_giphy_auto_load",
                checked = remoteGiphyChoices[previewAccountId] == true,
                savingFromStore = previewAccountId != null && previewAccountId in remoteGiphySaving,
                isStoreSaving = { it in remoteGiphyPreferences.savingAccounts.value },
                onBeforeDisable = remoteGiphyPreferences::revoke,
                onSave = remoteGiphyPreferences::setEnabled,
            )
        }
    }
}

/** App-lived save scope plus the in-flight consent saves, keyed by row and account, that keep a row locked. */
private class ConsentSaves(
    val scope: CoroutineScope,
) {
    val pending = mutableStateMapOf<String, Boolean>()
}

/**
 * Remembers [ConsentSaves] at screen level, above the lazy list, bound to an app-lived [scope] so scrolling a consent
 * row away or leaving Data usage neither cancels an in-flight save nor unlocks the row while the save is still pending.
 */
@Composable
private fun rememberConsentSaves(scope: CoroutineScope): ConsentSaves = remember(scope) { ConsentSaves(scope) }

/**
 * Switch row for a per-account remote-media consent: disabling calls [onBeforeDisable] first so it takes effect
 * immediately, then [onSave] persists in the app-lived [saves] scope and a false result shows a save-failed notice.
 */
@Composable
@Suppress("LongParameterList")
private fun DataUsageRemoteToggleRow(
    context: SettingsRowContext,
    appState: WhiteNoiseAppState,
    saves: ConsentSaves,
    accountRef: String?,
    accountId: String?,
    title: String,
    subtitle: String,
    explanation: String,
    @DrawableRes iconRes: Int,
    testTag: String,
    checked: Boolean,
    savingFromStore: Boolean,
    isStoreSaving: (String) -> Boolean,
    onBeforeDisable: (String) -> Unit,
    onSave: suspend (String, Boolean) -> Boolean,
) {
    val saveKey = accountId?.let { "$testTag/$it" }
    val saving = savingFromStore || (saveKey != null && saves.pending[saveKey] == true)
    SettingsSwitch(
        context = context,
        title = title,
        subtitle = subtitle,
        checked = checked,
        enabled = accountId != null && !saving,
        modifier = Modifier.testTag(testTag),
        explanation = explanation,
        onCheckedChange = { enabled ->
            val currentSaveKey = saveKey
            if (accountId != null && currentSaveKey != null) {
                val alreadySaving = saves.pending[currentSaveKey] == true || isStoreSaving(accountId)
                if (!alreadySaving) {
                    if (!enabled) onBeforeDisable(accountId)
                    saves.pending[currentSaveKey] = true
                    val launchGeneration = appState.runtimeGeneration
                    saves.scope.launch {
                        try {
                            val saved = onSave(accountId, enabled)
                            if (
                                !saved &&
                                appState.activeAccountRef == accountRef &&
                                appState.runtimeGeneration == launchGeneration
                            ) {
                                appState.present(R.string.public_jpeg_preview_save_failed)
                            }
                        } finally {
                            saves.pending.remove(currentSaveKey)
                        }
                    }
                }
            }
        },
        leading = { SettingsLeadingIcon(iconRes) },
    )
}

internal val MediaAutoDownloadNetwork.labelRes: Int
    @StringRes
    get() =
        when (this) {
            MediaAutoDownloadNetwork.WiFi -> R.string.network_wifi
            MediaAutoDownloadNetwork.Mobile -> R.string.network_mobile
            MediaAutoDownloadNetwork.Roaming -> R.string.network_roaming
            MediaAutoDownloadNetwork.Metered -> R.string.network_metered
        }

internal val MediaAutoDownloadType.labelRes: Int
    @StringRes
    get() =
        when (this) {
            MediaAutoDownloadType.Image -> R.string.download_photos
            MediaAutoDownloadType.Audio -> R.string.download_audio
            MediaAutoDownloadType.Video -> R.string.download_videos
            MediaAutoDownloadType.Document -> R.string.download_files
        }
