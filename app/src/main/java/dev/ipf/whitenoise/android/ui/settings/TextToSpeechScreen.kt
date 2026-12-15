package dev.ipf.whitenoise.android.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.TtsEngineChoice
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceOption
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceResolution
import dev.ipf.whitenoise.android.audio.tts.TtsVoiceUnavailableReason
import dev.ipf.whitenoise.android.audio.tts.shouldReportNoTtsEngine
import dev.ipf.whitenoise.android.state.TtsMediaMixVolume
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.resolvedTtsEnginePackage
import dev.ipf.whitenoise.android.state.selectTtsVoice
import dev.ipf.whitenoise.android.state.setTtsMediaMixEnabled
import dev.ipf.whitenoise.android.state.setTtsMediaMixVolume
import dev.ipf.whitenoise.android.state.ttsAutoReadForDevice
import dev.ipf.whitenoise.android.state.ttsEngineChoice
import dev.ipf.whitenoise.android.state.updateTtsAutoReadDeviceDefault
import dev.ipf.whitenoise.android.ui.common.SpeechChoice
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceDialog
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceEditor
import dev.ipf.whitenoise.android.ui.common.SpeechChoicePage
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import java.util.Locale

/** The device default row of auto-read on the Read Aloud screen. */
internal const val TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG = "tts_auto_read_global_default_row"

/** Which speech picker is open. */
private enum class SpeechSetting { Engine, Voice, Rate, Volume }

/**
 * Read Aloud: engine, voice and rate first, then the discovery status as a callout, then the auto-read and
 * speak-over-media preferences, then Refresh and Android's own speech settings. Engine, rate and volume are short
 * radio dialogs and the voices a catalog page (#4094); every row carries its own availability, because a listed
 * voice can still be unselectable (M063, M064). The rate's Custom editor opens inside its dialog.
 */
@Suppress("FunctionNaming", "LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun TextToSpeechScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val rateOverride by appState.ttsRatePreferences.rateOverride.collectAsState()
    val mediaMix by appState.ttsMediaMixPreferences.state.collectAsState()
    val engineChoice = appState.ttsEngineChoice()
    val voiceResolution = appState.ttsVoiceResolution
    val locale = LocalConfiguration.current.locales[0]
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshToken by remember { mutableIntStateOf(0) }
    var picker by rememberSaveable { mutableStateOf<SpeechSetting?>(null) }
    var customRateOpen by rememberSaveable { mutableStateOf(false) }
    var settingsFailed by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) refreshToken++
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(refreshToken) { appState.refreshTtsAvailability() }

    val resolvedPackage = appState.resolvedTtsEnginePackage()
    val showEngineChooser = engineChoice.showEngineChooser || engineChoice.engines.size > 1
    val engineLabel = engineChoice.engines.firstOrNull { it.packageName == resolvedPackage }?.label
    val selectedVoice = resolvedPackage?.let(appState.ttsVoicePreferences::selectedVoice)
    val effectiveVoiceLabel =
        voiceResolution.options.firstOrNull { it.key == voiceResolution.effectiveKey }?.label
            ?: voiceResolution.effectiveKey?.voiceName
    val status = ttsStatusRes(appState, voiceResolution)
    // A saved voice that is unavailable means the engine speaks with a different one; say so.
    val usingFallbackVoice = voiceResolution.requestedKey != null && !voiceResolution.isUsingRequestedVoice

    SettingsScaffold(title = stringResource(R.string.settings_read_aloud), onBack = onBack) {
        SettingsList {
            item(key = "search.TextToSpeech.1") {
                SettingsGroup(
                    modifier = Modifier.testTag("speech.engine.group"),
                    destination = SettingsDetail.TextToSpeech,
                    surface = "speech-engine",
                ) {
                    if (showEngineChooser && engineChoice.engines.isNotEmpty()) {
                        row("engine") { rowContext ->
                            SettingsLink(
                                context = rowContext,
                                title = stringResource(R.string.tts_settings_engine_title),
                                onClick = { picker = SpeechSetting.Engine },
                                explanation = stringResource(R.string.explanation_appearance_tts_engine),
                                value = engineLabel ?: stringResource(R.string.tts_settings_engine_not_chosen),
                                leading = { SettingsLeadingIcon(R.drawable.ic_memory) },
                            )
                        }
                    }
                    if (showTtsVoicePicker(voiceResolution)) {
                        row("voice") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.tts_voice_title),
                                onClick = { picker = SpeechSetting.Voice },
                                value =
                                    if (selectedVoice == null) {
                                        stringResource(R.string.tts_voice_automatic)
                                    } else {
                                        effectiveVoiceLabel ?: stringResource(R.string.tts_voice_unavailable)
                                    },
                                subtitle =
                                    if (usingFallbackVoice) {
                                        stringResource(
                                            R.string.tts_voice_effective_fallback,
                                            effectiveVoiceLabel ?: stringResource(R.string.tts_voice_unavailable),
                                        )
                                    } else {
                                        null
                                    },
                                enabled = resolvedPackage != null,
                                explanation = stringResource(R.string.explanation_appearance_tts_voice),
                                leading = { SettingsLeadingIcon(R.drawable.ic_text_to_speech) },
                            )
                        }
                    }
                    row("rate") { context ->
                        SettingsLink(
                            context = context,
                            title = stringResource(R.string.tts_settings_rate_title),
                            onClick = { picker = SpeechSetting.Rate },
                            explanation = stringResource(R.string.explanation_appearance_tts_rate),
                            value =
                                rateOverride?.let { ttsRateLabel(it, locale) }
                                    ?: stringResource(R.string.tts_settings_rate_system),
                            leading = { SettingsLeadingIcon(R.drawable.ic_speed) },
                        )
                    }
                }
            }
            if (status != null) {
                item(key = "search.TextToSpeech.2") {
                    SettingsCallout(
                        text = stringResource(status.textRes),
                        modifier = Modifier.testTag("speech.status"),
                        icon = status.iconRes,
                    )
                }
            }
            item(key = "search.TextToSpeech.3") {
                SettingsGroup(modifier = Modifier.testTag("speech.playback.group")) {
                    row("auto_read") { context ->
                        SettingsSwitch(
                            context = context,
                            title = stringResource(R.string.tts_auto_read_default_global_title),
                            checked = appState.ttsAutoReadForDevice().value,
                            onCheckedChange = { appState.updateTtsAutoReadDeviceDefault(it) },
                            modifier = Modifier.testTag(TTS_AUTO_READ_GLOBAL_DEFAULT_ROW_TAG),
                            subtitle = stringResource(R.string.tts_auto_read_default_global_subtitle),
                            explanation = stringResource(R.string.explanation_appearance_tts_auto_read),
                            leading = { SettingsLeadingIcon(R.drawable.ic_record_voice_over) },
                        )
                    }
                    row("media_mix") { context ->
                        SettingsSwitch(
                            context = context,
                            title = stringResource(R.string.tts_media_mix_title),
                            checked = mediaMix.enabled,
                            onCheckedChange = appState::setTtsMediaMixEnabled,
                            subtitle = stringResource(R.string.tts_media_mix_subtitle),
                            explanation = stringResource(R.string.explanation_appearance_tts_media_mix),
                            leading = { SettingsLeadingIcon(R.drawable.ic_volume_up) },
                        )
                    }
                    if (mediaMix.enabled) {
                        row("mix_volume") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.tts_media_mix_volume_title),
                                onClick = { picker = SpeechSetting.Volume },
                                explanation = stringResource(R.string.explanation_appearance_tts_mix_volume),
                                value = stringResource(ttsMediaMixVolumeLabel(mediaMix.volume)),
                                leading = { SettingsLeadingIcon(R.drawable.ic_volume_down) },
                            )
                        }
                    }
                }
            }
            item(key = "search.TextToSpeech.4") {
                SettingsGroup(modifier = Modifier.testTag("speech.system.group")) {
                    row("refresh") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.refresh),
                            onClick = { refreshToken++ },
                            explanation = stringResource(R.string.explanation_appearance_tts_refresh),
                            leading = { SettingsLeadingIcon(R.drawable.ic_refresh) },
                        )
                    }
                    row("android_settings") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.speech_android_settings),
                            onClick = { settingsFailed = !openSpeechSettings(context) },
                            explanation = stringResource(R.string.explanation_appearance_tts_android_settings),
                            leading = { SettingsLeadingIcon(R.drawable.ic_open_in_new) },
                        )
                    }
                }
            }
            if (settingsFailed) {
                item(key = "search.TextToSpeech.5") {
                    SettingsCallout(
                        text = stringResource(R.string.android_settings_open_failed),
                        modifier = Modifier.testTag("speech.settings_failed"),
                        isError = true,
                    )
                }
            }
        }
    }

    when (picker) {
        SpeechSetting.Engine ->
            SpeechChoiceDialog(
                title = stringResource(R.string.tts_settings_engine_title),
                choices =
                    speechEngineChoices(engineChoice, resolvedPackage) { enginePackage ->
                        picker = null
                        appState.selectTtsEngine(enginePackage)
                    },
                onDismiss = { picker = null },
            )
        // Voices are a catalog that can run to dozens of entries, so they get a page with Back (#4094).
        SpeechSetting.Voice ->
            SpeechChoicePage(
                title = stringResource(R.string.tts_voice_title),
                choices =
                    listOf(
                        SpeechChoice(
                            title = stringResource(R.string.tts_voice_automatic),
                            selected = selectedVoice == null,
                            subtitle = stringResource(R.string.tts_voice_automatic_description),
                        ) {
                            picker = null
                            appState.selectTtsVoice(null)
                        },
                    ) +
                        voiceResolution.options.map { voice ->
                            speechVoiceChoice(voice, locale, selectedVoice == voice.key) {
                                picker = null
                                appState.selectTtsVoice(voice.key)
                            }
                        },
                onDismiss = { picker = null },
            )
        SpeechSetting.Rate ->
            SpeechChoiceDialog(
                title = stringResource(R.string.tts_settings_rate_title),
                choices =
                    speechRateChoices(
                        rateOverride = rateOverride,
                        locale = locale,
                        onPick = { rate ->
                            picker = null
                            appState.setTtsRateOverride(rate)
                        },
                        onCustom = { customRateOpen = true },
                    ),
                onDismiss = {
                    picker = null
                    customRateOpen = false
                },
                editor =
                    if (customRateOpen) {
                        speechCustomRateEditor(
                            initialRate = rateOverride ?: appState.ttsRatePreferences.resolvedRate(),
                            locale = locale,
                            onBack = { customRateOpen = false },
                        ) { rate ->
                            picker = null
                            customRateOpen = false
                            appState.setTtsRateOverride(rate)
                        }
                    } else {
                        null
                    },
            )
        SpeechSetting.Volume ->
            SpeechChoiceDialog(
                title = stringResource(R.string.tts_media_mix_volume_title),
                choices =
                    TtsMediaMixVolume.entries.map { volume ->
                        SpeechChoice(
                            title = stringResource(ttsMediaMixVolumeLabel(volume)),
                            selected = mediaMix.volume == volume,
                            subtitle = stringResource(ttsMediaMixVolumeDescription(volume)),
                        ) {
                            picker = null
                            appState.setTtsMediaMixVolume(volume)
                        }
                    },
                onDismiss = { picker = null },
            )
        null -> Unit
    }
}

/**
 * The Engine dialog's rows, each with its trust line, and Android's default engine also labelled "System default"
 * (#4348). Only the engine Read Aloud uses ([resolvedPackage]) is selected. With none resolved, no engine is attached
 * until one is chosen, so every row stays unselected. [onPick] receives the tapped engine's package.
 */
@Composable
internal fun speechEngineChoices(
    engineChoice: TtsEngineChoice,
    resolvedPackage: String?,
    onPick: (String) -> Unit,
): List<SpeechChoice> =
    engineChoice.engines.map { engine ->
        val trust =
            stringResource(
                if (engine.trust == EngineTrust.Local) {
                    R.string.tts_settings_engine_local
                } else {
                    R.string.tts_settings_engine_unknown
                },
            )
        val systemDefault = engine.packageName == engineChoice.defaultPackage
        SpeechChoice(
            title = engine.label,
            selected = engine.packageName == resolvedPackage,
            subtitle = if (systemDefault) stringResource(R.string.tts_settings_engine_system_default, trust) else trust,
        ) { onPick(engine.packageName) }
    }

/** One voice with its language and why it can or cannot be used. */
@Composable
internal fun speechVoiceChoice(
    voice: TtsVoiceOption,
    locale: Locale,
    selected: Boolean,
    onClick: () -> Unit,
): SpeechChoice {
    val localeLabel = Locale.forLanguageTag(voice.localeTag).getDisplayName(locale).ifBlank { voice.localeTag }
    val reason =
        stringResource(
            when (voice.unavailableReason) {
                TtsVoiceUnavailableReason.InvalidIdentity -> R.string.tts_voice_invalid_identity
                TtsVoiceUnavailableReason.NotInstalled -> R.string.tts_voice_not_installed
                TtsVoiceUnavailableReason.RequiresNetwork -> R.string.tts_voice_requires_network
                TtsVoiceUnavailableReason.Ambiguous -> R.string.tts_voice_ambiguous
                null -> R.string.tts_voice_available_offline
            },
        )
    return SpeechChoice(
        title = voice.label,
        selected = selected,
        subtitle = "$localeLabel. $reason",
        enabled = voice.selectable,
        accessibilityLabel = "${voice.label}. $localeLabel. $reason",
        onClick = onClick,
    )
}

/**
 * The Speech rate dialog's Custom editor: a rate outside the presets, typed in place of the rows and applied through
 * [onRateSelected] only when it parses inside the supported range. Back returns to the rows.
 */
@Composable
private fun speechCustomRateEditor(
    initialRate: Float,
    locale: Locale,
    onBack: () -> Unit,
    onRateSelected: (Float) -> Unit,
): SpeechChoiceEditor {
    val input = rememberTextFieldState(ttsRateInputValue(initialRate, locale))
    var attempted by remember { mutableStateOf(false) }
    val parsed = parseTtsRateInput(input.text.toString(), locale)
    val invalidMessage = if (attempted && parsed == null) stringResource(R.string.tts_rate_custom_error) else null
    val title = stringResource(R.string.tts_rate_custom)
    return SpeechChoiceEditor(
        title = title,
        onBack = onBack,
        content = {
            WhiteNoiseTextField(
                state = input,
                modifier = Modifier.fillMaxWidth().testTag("speech.custom_rate"),
                label = { Text(stringResource(R.string.tts_settings_rate_title)) },
                supportingText = { Text(stringResource(R.string.tts_rate_custom_error)) },
                errorMessage = invalidMessage,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        },
        confirm = {
            TextButton(
                onClick = {
                    attempted = true
                    parsed?.let { rate -> close { onRateSelected(rate) } }
                },
                enabled = acceptsInput,
                modifier = Modifier.testTag("speech.custom_rate.apply"),
            ) { Text(stringResource(R.string.tts_rate_apply)) }
        },
    )
}

/** Retains the Automatic reset action when a saved voice outlives the engine's optional catalogue. */
internal fun showTtsVoicePicker(resolution: TtsVoiceResolution): Boolean =
    resolution.options.isNotEmpty() || resolution.effectiveKey != null || resolution.requestedKey != null

/** A missing optional catalogue is not a speech failure; only a known catalogue can establish unavailable voices. */
internal fun hasUnavailableTtsVoiceCatalog(resolution: TtsVoiceResolution): Boolean {
    val hasCatalog = resolution.options.isNotEmpty()
    return hasCatalog && resolution.effectiveKey == null
}

/** The discovery state worth telling the user about, or null while everything is usable. */
private fun ttsStatusRes(
    appState: WhiteNoiseAppState,
    voiceResolution: TtsVoiceResolution,
): SpeechStatus? =
    when {
        shouldReportNoTtsEngine(appState.ttsResolution) ->
            SpeechStatus(R.string.speech_no_engine, R.drawable.ic_warning)
        !appState.ttsDiscoveryComplete -> SpeechStatus(R.string.speech_discovering, R.drawable.ic_info)
        needsSpeechEngineChoice(appState.ttsEngineChoice(), appState.resolvedTtsEnginePackage()) ->
            SpeechStatus(R.string.speech_choose_engine, R.drawable.ic_info)
        hasUnavailableTtsVoiceCatalog(voiceResolution) ->
            SpeechStatus(R.string.tts_voice_unavailable, R.drawable.ic_warning)
        else -> null
    }

/**
 * True when engines are installed but none resolves: several engines, an Android default that is not a known
 * on-device engine and no saved choice. No engine is attached then, so Read Aloud waits for the person to choose.
 */
internal fun needsSpeechEngineChoice(
    engineChoice: TtsEngineChoice,
    resolvedPackage: String?,
): Boolean = engineChoice.engines.isNotEmpty() && resolvedPackage == null

/** Hands off to Android's own speech settings, falling back to the settings root. */
private fun openSpeechSettings(context: android.content.Context): Boolean =
    runCatching { context.startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
        .recoverCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
        .isSuccess

/** One discovery notice: its copy and the glyph that matches its severity. */
private data class SpeechStatus(
    @param:StringRes val textRes: Int,
    @param:DrawableRes val iconRes: Int,
)
