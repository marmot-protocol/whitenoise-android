package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationDeliveryMode
import dev.ipf.whitenoise.android.audio.VOICE_RECOGNITION_SERVICE_SETTING
import dev.ipf.whitenoise.android.audio.conversationDictationRecognitionServiceComponent
import dev.ipf.whitenoise.android.audio.hasVerifiedOfflineSpeechProvider
import dev.ipf.whitenoise.android.audio.resolveConversationDictationProvider
import dev.ipf.whitenoise.android.core.openExternalStoreListing
import dev.ipf.whitenoise.android.state.ConversationDictationPreferences
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.discoverDictationProviders
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.SpeechChoice
import dev.ipf.whitenoise.android.ui.common.SpeechChoiceDialog
import dev.ipf.whitenoise.android.ui.common.observeLifecycleEvent
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/** Which dictation picker is open. */
private enum class DictationSetting { Finish, Result }

/**
 * Dictation: the recognition provider, when a pause ends a phrase, and — only once a pause can end one — what
 * automatic completion does with the transcript, followed by Android's own voice-input settings. Sending on finish
 * keeps its safety note (D04: provider precedence and the delivery default stay production's).
 */
@Suppress("LongMethod")
@Composable
internal fun DictationSettingsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    isOfflineSpeechToTextInstalled: (Context) -> Boolean = ::offlineSpeechToTextInstalled,
    openOfflineSpeechToTextListing: (Context) -> Boolean = ::openOfflineSpeechToTextListing,
    resolveOfflineProvider: suspend (Context, WhiteNoiseAppState) -> Boolean? =
        ::resolveVerifiedOfflineDictationProvider,
) {
    val context = LocalContext.current
    val preferences by appState.conversationDictationPreferences.state.collectAsState()
    var refreshToken by remember { mutableIntStateOf(0) }
    var picker by rememberSaveable { mutableStateOf<DictationSetting?>(null) }
    var providerSheetOpen by remember { mutableStateOf(false) }
    var settingsFailed by remember { mutableStateOf(false) }
    var osttOpenFailed by remember { mutableStateOf(false) }
    val speechApps = remember { DictationSpeechAppStatus() }

    observeLifecycleEvent(Lifecycle.Event.ON_RESUME, skipInitialReplay = true) { refreshToken++ }
    LaunchedEffect(appState, context, refreshToken, preferences.providerSelection, isOfflineSpeechToTextInstalled) {
        speechApps.refresh(
            isOsttInstalled = { isOfflineSpeechToTextInstalled(context) },
            resolveOfflineProvider = { resolveOfflineProvider(context, appState) },
        )
    }

    SettingsScaffold(title = stringResource(R.string.dictation_settings_title), onBack = onBack) {
        SettingsList {
            item(key = "search.DictationSettings.1") {
                DictationProviderExplainer(speechApps.providerResolved, speechApps.verifiedOfflineProvider)
            }
            if (!speechApps.osttInstalled) {
                item(key = "search.DictationSettings.2") {
                    SettingsGroup(modifier = Modifier.testTag("dictation.ostt_recommendation.group")) {
                        actionRow(
                            "open",
                            R.string.dictation_ostt_recommendation_title,
                            {
                                osttOpenFailed = !openOfflineSpeechToTextListing(context)
                            },
                            iconRes = R.drawable.ic_download,
                            explanationRes = R.string.explanation_appearance_dictation_ostt,
                            subtitleRes = R.string.dictation_ostt_recommendation_summary,
                        )
                    }
                }
                if (osttOpenFailed) {
                    item(key = "search.DictationSettings.3") {
                        SettingsCallout(
                            text = stringResource(R.string.dictation_ostt_recommendation_open_failed),
                            modifier = Modifier.testTag("dictation.ostt_recommendation.open_failed"),
                            isError = true,
                        )
                    }
                }
            }
            item(key = "search.DictationSettings.4") {
                SettingsGroup(
                    modifier = Modifier.testTag("dictation.preferences.group"),
                    destination = SettingsDetail.Dictation,
                    surface = "dictation-preferences",
                ) {
                    linkRow(
                        "provider",
                        R.string.dictation_provider_title,
                        { providerSheetOpen = true },
                        iconRes = R.drawable.ic_mic,
                        explanationRes = R.string.explanation_appearance_dictation_provider,
                        value = {
                            preferences.providerSelection?.let { "${it.appName} — ${it.engineName}" }
                                ?: stringResource(R.string.dictation_provider_automatic)
                        },
                    )
                    switchRow(
                        "pause_other_audio",
                        R.string.dictation_pause_other_audio_title,
                        preferences.pauseOtherAudio,
                        appState.conversationDictationPreferences::setPauseOtherAudio,
                        iconRes = R.drawable.ic_pause,
                        explanationRes = R.string.explanation_appearance_dictation_pause_other_audio,
                        subtitleRes = R.string.dictation_pause_other_audio_subtitle,
                        modifier = Modifier.testTag("dictation.pause_other_audio"),
                    )
                    linkRow(
                        "finish",
                        R.string.dictation_finish_title,
                        { picker = DictationSetting.Finish },
                        iconRes = R.drawable.ic_timer_off,
                        explanationRes = R.string.explanation_appearance_dictation_finish,
                        value = { dictationFinishLabel(preferences.finishAfterSilenceMillis) },
                    )
                    // Only automatic completion consults this, so it has nothing to say while
                    // Paste and Send are the only things that can end a dictation.
                    if (preferences.finishAfterSilenceMillis != null) {
                        linkRow(
                            "result",
                            R.string.dictation_result_title,
                            { picker = DictationSetting.Result },
                            iconRes = R.drawable.ic_input,
                            explanationRes = R.string.explanation_appearance_dictation_result,
                            value = { stringResource(dictationDeliveryLabel(preferences.silenceDeliveryMode)) },
                        )
                    }
                }
            }
            if (preferences.finishAfterSilenceMillis != null &&
                preferences.silenceDeliveryMode == ConversationDictationDeliveryMode.SendOnFinish
            ) {
                item(key = "search.DictationSettings.5") {
                    SettingsExplainer(stringResource(R.string.dictation_send_safety_note))
                }
            }
            item(key = "search.DictationSettings.6") {
                SettingsGroup(modifier = Modifier.testTag("dictation.system.group")) {
                    actionRow(
                        "android_settings",
                        R.string.speech_android_settings,
                        { settingsFailed = !openVoiceInputSettings(context) },
                        iconRes = R.drawable.ic_open_in_new,
                        explanationRes = R.string.explanation_appearance_dictation_android_settings,
                    )
                }
            }
            if (settingsFailed) {
                item(key = "search.DictationSettings.7") {
                    SettingsCallout(
                        text = stringResource(R.string.android_settings_open_failed),
                        modifier = Modifier.testTag("dictation.settings_failed"),
                        isError = true,
                    )
                }
            }
        }
    }

    if (providerSheetOpen) {
        DictationProviderChooser(
            appState,
            onSelected = { providerSheetOpen = false },
            onDismiss = { providerSheetOpen = false },
        )
    }
    when (picker) {
        DictationSetting.Finish ->
            SpeechChoiceDialog(
                title = stringResource(R.string.dictation_finish_title),
                choices =
                    listOf(
                        SpeechChoice(
                            title = stringResource(R.string.dictation_finish_manual),
                            selected = preferences.finishAfterSilenceMillis == null,
                        ) {
                            picker = null
                            appState.conversationDictationPreferences.setFinishAfterSilenceMillis(null)
                        },
                    ) +
                        ConversationDictationPreferences.ALLOWED_SILENCE_MILLIS.sorted().map { millis ->
                            SpeechChoice(
                                title = dictationFinishLabel(millis),
                                selected = preferences.finishAfterSilenceMillis == millis,
                            ) {
                                picker = null
                                appState.conversationDictationPreferences.setFinishAfterSilenceMillis(millis)
                            }
                        },
                onDismiss = { picker = null },
            )
        DictationSetting.Result ->
            SpeechChoiceDialog(
                title = stringResource(R.string.dictation_result_title),
                choices =
                    ConversationDictationDeliveryMode.entries.map { mode ->
                        SpeechChoice(
                            title = stringResource(dictationDeliveryLabel(mode)),
                            selected = preferences.silenceDeliveryMode == mode,
                            subtitle = stringResource(dictationDeliveryDescription(mode)),
                        ) {
                            picker = null
                            appState.conversationDictationPreferences.setSilenceDeliveryMode(mode)
                        }
                    },
                onDismiss = { picker = null },
            )
        null -> Unit
    }
}

/**
 * Shows provider-specific privacy copy only after the effective provider is known. Until then the last known copy
 * takes up its space, unseen and unannounced, so the rows below keep their place.
 */
@Composable
private fun DictationProviderExplainer(
    providerResolved: Boolean,
    verifiedOfflineProvider: Boolean?,
) {
    val message =
        if (verifiedOfflineProvider == true) {
            R.string.dictation_settings_explainer_offline
        } else {
            R.string.dictation_settings_explainer
        }
    SettingsExplainer(
        text = stringResource(message),
        modifier = if (providerResolved) Modifier else Modifier.alpha(0f).clearAndSetSemantics {},
    )
}

/** "Finish manually", or the silence threshold in whole seconds. */
@Composable
private fun dictationFinishLabel(finishAfterSilenceMillis: Long?): String =
    finishAfterSilenceMillis?.let {
        val seconds = (it / MILLIS_PER_SECOND).toInt()
        pluralStringResource(R.plurals.dictation_finish_after_silence, seconds, seconds)
    } ?: stringResource(R.string.dictation_finish_manual)

/** What automatic completion does with the transcript. */
@androidx.annotation.StringRes
private fun dictationDeliveryLabel(mode: ConversationDictationDeliveryMode): Int =
    when (mode) {
        ConversationDictationDeliveryMode.PasteIntoDraft -> R.string.dictation_result_paste
        ConversationDictationDeliveryMode.SendOnFinish -> R.string.dictation_result_send
    }

/** The consequence of each delivery mode, shown beneath it in the picker. */
@androidx.annotation.StringRes
private fun dictationDeliveryDescription(mode: ConversationDictationDeliveryMode): Int =
    when (mode) {
        ConversationDictationDeliveryMode.PasteIntoDraft -> R.string.dictation_result_paste_description
        ConversationDictationDeliveryMode.SendOnFinish -> R.string.dictation_result_send_description
    }

/** Hands off to Android's voice-input settings, falling back to the settings root. */
private fun openVoiceInputSettings(context: Context): Boolean =
    runCatching { context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
        .recoverCatching { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
        .isSuccess

/** The last finished checks of this device's speech apps. They hold no account data; read and written on Main. */
private var lastOsttInstalled = true
private var lastVerifiedOfflineProvider: Boolean? = null

/** What the page knows about this device's speech apps, starting from what the last visit found. */
private class DictationSpeechAppStatus {
    var osttInstalled by mutableStateOf(lastOsttInstalled)
        private set
    var verifiedOfflineProvider by mutableStateOf(lastVerifiedOfflineProvider)
        private set

    /** Whether [verifiedOfflineProvider] was checked for this visit rather than carried over from the last one. */
    var providerResolved by mutableStateOf(false)
        private set

    /** Runs both checks at once and publishes the quick package check without waiting for provider discovery. */
    suspend fun refresh(
        isOsttInstalled: () -> Boolean,
        resolveOfflineProvider: suspend () -> Boolean?,
    ) = coroutineScope {
        providerResolved = false
        val provider = async { runCatchingCancellable { resolveOfflineProvider() }.getOrNull() }
        osttInstalled =
            withContext(Dispatchers.IO) { runCatchingCancellable { isOsttInstalled() }.getOrDefault(true) }
        lastOsttInstalled = osttInstalled
        verifiedOfflineProvider = provider.await()
        lastVerifiedOfflineProvider = verifiedOfflineProvider
        providerResolved = true
    }
}

/** Package visibility is declared in the manifest so this is deterministic on Android 11+. */
internal fun offlineSpeechToTextInstalled(ctx: Context): Boolean = ctx.packageManager.hasVerifiedOfflineSpeechProvider()

/** Mirrors the provider precedence used when a new dictation session starts. */
private suspend fun resolveVerifiedOfflineDictationProvider(
    context: Context,
    appState: WhiteNoiseAppState,
): Boolean? {
    val choices = appState.discoverDictationProviders().flatMap { it.choices }
    val rawService =
        withContext(Dispatchers.IO) {
            Settings.Secure.getString(context.contentResolver, VOICE_RECOGNITION_SERVICE_SETTING)
        }
    val androidSelected = conversationDictationRecognitionServiceComponent(rawService)
    val saved = appState.conversationDictationPreferences.current().providerSelection
    return resolveConversationDictationProvider(androidSelected, saved, choices)?.verifiedOffline
}

/** Prefer the Zapstore app, then let Android open the same listing in a browser, always in a new task. */
internal fun openOfflineSpeechToTextListing(
    context: Context,
    startActivity: (Intent) -> Unit = context::startActivity,
): Boolean =
    openExternalStoreListing(
        context = context,
        listingUrl = OSTT_ZAPSTORE_URL,
        startActivity = startActivity,
    )

private const val MILLIS_PER_SECOND = 1_000L
internal const val OSTT_ZAPSTORE_URL =
    "https://zapstore.dev/apps/naddr1qqtkzurs9ehkvenvd9hx2umsv4jkx6r5da6x27r5qyv8wumn8ghj7un9d3shjtn6v9c8xar0wfjjuer9wcpzpys5pkhzxd9dqp4ger8du6p5f6y43tcnzqktjzmwvahq5vumtay4qvzqqqr7pv8t57pf"
