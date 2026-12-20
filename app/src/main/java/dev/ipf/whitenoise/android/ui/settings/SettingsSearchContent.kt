package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.Lifecycle
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import dev.ipf.whitenoise.android.state.AppThemeMode
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.observedNativePushCapability
import dev.ipf.whitenoise.android.state.refreshNativePushCapabilityInBackground
import dev.ipf.whitenoise.android.state.ttsEngineChoice
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactSearchField
import dev.ipf.whitenoise.android.ui.common.observeLifecycleEvent
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.common.searchExpandReveal
import kotlinx.coroutines.delay

@Suppress("FunctionNaming")
@Composable
internal fun SettingsSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    WhiteNoiseCompactSearchField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = stringResource(R.string.settings_search),
        clearDescription = stringResource(R.string.clear_search),
        outlined = true,
        modifier =
            Modifier
                .fillMaxWidth()
                .searchExpandReveal(query)
                .focusRequester(focus)
                .testTag("settings.search.field"),
    )
}

@Suppress("FunctionNaming")
@Composable
internal fun SettingsSearchResults(
    results: List<SettingsSearchDocument>,
    state: LazyListState,
    onSelect: (SettingsSearchEntry) -> Unit,
    animationsEnabled: Boolean = rememberSystemAnimationsEnabled(),
) {
    val ranks = results.mapIndexed { index, document -> document.entry.id to index }.toMap()
    SettingsList(
        state = state,
        listTag = "settings.search.results",
        itemModifier = { key ->
            val rank = (key as? String)?.let(ranks::get) ?: results.size
            // The strongest match stays flush below the toolbar. Lower rows retain
            // membership motion; disappearing rows retire without stale input nodes.
            Modifier
                .animateItem(
                    fadeInSpec = if (animationsEnabled && rank > 0) tween(SETTINGS_SEARCH_MEMBERSHIP_MILLIS) else null,
                    placementSpec =
                        if (animationsEnabled && rank > 0) tween(SETTINGS_SEARCH_PLACEMENT_MILLIS) else null,
                    fadeOutSpec = null,
                ).zIndex(-rank.toFloat())
        },
    ) {
        if (results.isEmpty()) {
            item(key = "settings.search.empty") {
                SettingsExplainer(stringResource(R.string.settings_search_no_results))
            }
        }
        results.forEach { document ->
            item(key = document.entry.id) {
                SettingsGroup {
                    row(document.entry.id) { context ->
                        SettingsLink(
                            context = context,
                            title = document.title,
                            subtitle =
                                listOf(
                                    document.category,
                                    document.summary,
                                ).filter(String::isNotBlank).joinToString("\n"),
                            onClick = { onSelect(document.entry) },
                            modifier = Modifier.testTag("settings.search.result.${document.entry.id}"),
                            leading = { SettingsLeadingIcon(document.entry.categoryIcon()) },
                        )
                    }
                }
            }
        }
    }
}

private const val SETTINGS_SEARCH_MEMBERSHIP_MILLIS = 120

/** Search results settle into their new ranks on this clock. */
private const val SETTINGS_SEARCH_PLACEMENT_MILLIS = 200

/** A result borrows its hub category's glyph; categories outside the hub fall back to search. */
@DrawableRes
private fun SettingsSearchEntry.categoryIcon(): Int =
    SettingsHomeRow.entries.firstOrNull { it.titleRes == categoryRes || it.detail == destination }?.iconRes
        ?: R.drawable.ic_search

/** Observes prerequisites and refreshes device credential and push capability off-main on subsequent resumes. */
@Composable
internal fun settingsSearchEligibility(
    appState: WhiteNoiseAppState,
    searchOpen: Boolean,
): SettingsSearchEligibility {
    var resumedRevision by remember { mutableIntStateOf(0) }
    observeLifecycleEvent(Lifecycle.Event.ON_RESUME, appState, skipInitialReplay = true) {
        resumedRevision++
        appState.notificationDelivery.refreshNativePushCapabilityInBackground()
    }
    LaunchedEffect(appState, searchOpen, resumedRevision) {
        if (searchOpen) appState.appLock.refreshCredentialAvailability()
    }
    val pushAvailable = appState.notificationDelivery.observedNativePushCapability().isAvailable
    val mediaMix by appState.ttsMediaMixPreferences.state.collectAsState()
    val dictation by appState.conversationDictationPreferences.state.collectAsState()
    return settingsSearchEligibilitySnapshot(
        appState,
        pushAvailable,
        mediaMix.enabled,
        dictation.finishAfterSilenceMillis != null,
    )
}

/** Fresh activation snapshot reads only existing in-memory state; it does not discover capabilities. */
@Suppress("CyclomaticComplexMethod") // One audited snapshot of independent UI prerequisites.
internal fun settingsSearchEligibilitySnapshot(
    appState: WhiteNoiseAppState,
    pushAvailable: Boolean,
    mediaMixEnabled: Boolean = appState.ttsMediaMixPreferences.state.value.enabled,
    dictationAutoFinish: Boolean =
        appState.conversationDictationPreferences.state.value.finishAfterSilenceMillis !=
            null,
): SettingsSearchEligibility {
    val engineChoice = appState.ttsEngineChoice()
    val hidden =
        buildSet {
            if (appState.ttsDiscoveryComplete) {
                if (!(engineChoice.showEngineChooser || engineChoice.engines.size > 1) ||
                    engineChoice.engines.isEmpty()
                ) {
                    add("TextToSpeech.engine")
                }
                if (!showTtsVoicePicker(appState.ttsVoiceResolution)) add("TextToSpeech.voice")
            }
            if (!mediaMixEnabled) add("TextToSpeech.mix_volume")
            if (appState.appLock.deviceCredentialAvailable) add("Privacy.security_settings")
            val appLockActive =
                appState.appLock.required &&
                    (appState.appLock.usesPasscodeCover || appState.appLock.deviceCredentialAvailable)
            if (!appLockActive) add("Privacy.auto_lock")
            if (!(appState.appLock.required && appState.appLock.usesPasscodeCover)) {
                add("AppLock.change_passcode")
                add("AppLock.biometric_shortcut")
            }
            if (!dictationAutoFinish) add("Dictation.result")
            if (!appState.runtimeMirrors.blocks.offersBlockedUsersRow()) add("DevicePrivacy.blocked_users")
            if (appState.activeAccount?.localSigning != true) {
                add("Account.private_key")
                add("AccountKeys.copy_private_key")
                add("AccountKeys.export_encrypted")
                add("AccountKeys.export_raw")
            }
            if (!linkedDevicesAvailable()) add("Account.linked_devices")
            if (appState.accounts.size != 1) add("Home.add_profile")
            if (appState.accounts.size <= 1) add("Home.switch_profile")
            if (!BuildConfig.SELF_UPDATE_ENABLED ||
                !appState.appUpdateInfo.isUpdateAvailable
            ) {
                add("Home.update_available")
            }
            if (!BuildConfig.SELF_UPDATE_ENABLED ||
                appState.appUpdateInfo.isUpdateAvailable
            ) {
                add("Home.update_controls")
            }
        }
    return SettingsSearchEligibility(
        hasAccount = appState.activeAccount != null,
        developer = appState.developerMode,
        amoled = appState.themeMode == AppThemeMode.Amoled,
        pushAvailable = pushAvailable,
        hiddenIds = hidden,
    )
}

internal val LocalSettingsSearchTarget = staticCompositionLocalOf<SettingsSearchEntry?> { null }
internal val LocalSettingsSearchRevealConsumed = staticCompositionLocalOf { false }
internal val LocalSettingsSearchOnReveal = staticCompositionLocalOf<() -> Unit> { {} }
internal val LocalSettingsSearchItemKey = staticCompositionLocalOf<Any?> { null }

/** A visual/accessibility reveal, never an invocation of the existing control's action. */
@Suppress("FunctionNaming")
@Composable
internal fun SettingsSearchRowReveal(
    rowKey: String?,
    modifier: Modifier = Modifier.fillMaxWidth(),
    content: @Composable () -> Unit,
) {
    val target = LocalSettingsSearchTarget.current
    val itemKey = LocalSettingsSearchItemKey.current
    val anchoredTarget = target?.takeIf { it.rowKey != null || it.itemKey != null }
    val selected =
        anchoredTarget != null && anchoredTarget.rowKey == rowKey && anchoredTarget.itemKey == itemKey
    val consumed = LocalSettingsSearchRevealConsumed.current
    val onReveal = LocalSettingsSearchOnReveal.current
    val revealedText =
        stringResource(R.string.settings_search_revealed, target?.let { stringResource(it.titleRes) }.orEmpty())
    val requester = remember { BringIntoViewRequester() }
    var highlighted by remember(target?.id) { mutableStateOf(selected && !consumed) }
    LaunchedEffect(selected, target?.id) {
        if (selected && !consumed) {
            androidx.compose.runtime.withFrameNanos { }
            requester.bringIntoView()
            onReveal()
            delay(SETTINGS_SEARCH_HIGHLIGHT_MILLIS)
            highlighted = false
        }
    }
    Box(
        modifier
            .bringIntoViewRequester(requester)
            .then(
                if (highlighted) {
                    Modifier.border(
                        2.dp,
                        MaterialTheme.colorScheme.primary,
                        MaterialTheme.shapes.small,
                    )
                } else {
                    Modifier
                },
            ).semantics {
                if (highlighted) {
                    liveRegion = LiveRegionMode.Polite
                    stateDescription = revealedText
                }
            },
    ) { content() }
}

private const val SETTINGS_SEARCH_HIGHLIGHT_MILLIS = 2200L
