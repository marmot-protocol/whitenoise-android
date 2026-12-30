package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.HostPerformanceOperationFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DateFormatPreference
import dev.ipf.whitenoise.android.core.DateTimeFormatState
import dev.ipf.whitenoise.android.core.TimeFormatPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Callbacks [AppHostSettings] needs from the process-wide app state. */
internal interface AppHostSettingsHost {
    val activeAccountRef: String?
    val mutationsScope: CoroutineScope

    /** The account id hex for the signed-in account labelled [accountRef], or null when it is not listed. */
    fun accountIdHex(accountRef: String): String?

    /** Commits one preference transaction off-main under the shared host preference commit mutex. */
    fun persistHostSetting(edit: SharedPreferences.Editor.() -> Unit)

    fun beginHostPerformance(operation: HostPerformanceOperationFfi): HostPerformanceAttempt

    fun refreshNativeAttachmentPermissions(): Job?

    fun notifyAllowChatScreenshotsChanged(enabled: Boolean)

    fun presentTransient(
        @StringRes titleRes: Int,
        kind: TransientNoticeKind,
    )
}

/**
 * Owns the device-local preferences, their Compose state and persistence that
 * [WhiteNoiseAppState] used to hold inline: appearance, developer switches,
 * media and keyboard behaviour, the app language and the per-account media
 * auto-download matrix.
 */
@Suppress("TooManyFunctions") // One cohesive settings owner; each function persists a single preference.
internal class AppHostSettings(
    private val preferences: SharedPreferences,
    private val hostPreferenceCommitMutex: Mutex,
    private val host: AppHostSettingsHost,
) {
    var developerMode by mutableStateOf(preferences.getBoolean(DEVELOPER_MODE_KEY, false))
        private set

    /**
     * Developer-only streaming-debug toggle. When ON, the conversation renders
     * MLS-signaling and other non-chat kinds as debug rows inline. Stored
     * independently, but only takes effect through
     * [streamingDebugEnabled], which also requires [developerMode] — turning
     * developer mode off suppresses the debug rows without clearing this value.
     */
    var streamingDebugMode by mutableStateOf(preferences.getBoolean(STREAMING_DEBUG_MODE_KEY, false))
        private set

    /**
     * True only when both developer mode and the streaming-debug toggle are on.
     * The conversation timeline must read this (never [streamingDebugMode]
     * alone) so debug rows never leak when developer mode is off.
     */
    val streamingDebugEnabled: Boolean
        get() = developerMode && streamingDebugMode

    /**
     * Force the IME into incognito mode for every text field in the app (#405).
     * Default ON to match the app's privacy positioning: messages typed in an
     * E2EE chat must not leak back out through keyboard learning / cloud sync.
     * This is an Android platform preference (UI behavior), not Marmot protocol
     * data, so SharedPreferences is the correct home per AGENTS.md.
     */
    var forceIncognitoKeyboard by mutableStateOf(preferences.getBoolean(FORCE_INCOGNITO_KEYBOARD_KEY, true))
        private set

    /** Controls verified, ordinary file handoffs on this device. APKs always use their own warning. */
    var askBeforeOpeningFiles by mutableStateOf(preferences.getBoolean(ASK_BEFORE_OPENING_FILES_KEY, true))
        private set

    /**
     * User override for chat-surface FLAG_SECURE (#800, #1091). Default ON
     * permits chat screenshots and real Recents thumbnails; turning the
     * "Hide app preview in Recents" setting ON clears this and keeps the flag
     * set only for message surfaces. Identity / secret-key surfaces stay secure
     * unconditionally at their call sites.
     */
    var allowChatScreenshotsInChats by mutableStateOf(ChatScreenshotPreferences.readAllowChatScreenshots(preferences))
        private set

    var themeMode by mutableStateOf(AppThemeMode.fromPreference(preferences.getString(THEME_MODE_KEY, null)))
        private set

    /**
     * In-app font-size step (#403). Multiplies the theme typography's sp
     * sizes on top of the OS font scale. Android platform preference (UI
     * behavior), so SharedPreferences is the correct home per AGENTS.md.
     */
    var fontScale by mutableStateOf(AppFontScale.fromPreference(preferences.getString(FONT_SCALE_KEY, null)))
        private set

    private var durableFontScale = fontScale
    private var fontScaleSaveRevision = 0L

    var appFont by mutableStateOf(AppFont.fromPreference(preferences.getString(APP_FONT_KEY, null)))
        private set

    private val mediaAutoDownloadMatrixCache =
        java.util.concurrent.ConcurrentHashMap<String, Pair<String, MediaAutoDownloadMatrix>>()

    /**
     * Per-account media auto-download matrix (issue #407). Reloaded whenever
     * the active account changes (see [reloadMediaAutoDownloadMatrix]); the
     * bubble call sites key their gate `remember` on this so flipping a toggle
     * re-gates undownloaded media immediately.
     */
    var mediaAutoDownloadMatrix by mutableStateOf(loadMediaAutoDownloadMatrix(host.activeAccountRef))
        private set

    var mediaQuality by mutableStateOf(
        MediaQuality.fromPreference(preferences.getString(MEDIA_QUALITY_KEY, null)),
    )
        private set

    /** Whether Low-data mode is active; overlays bandwidth caps without erasing saved settings. */
    var lowDataMode by mutableStateOf(preferences.getBoolean(LOW_DATA_MODE_KEY, false))
        private set

    /** Effective outgoing media quality, capped to [MediaQuality.Low] while [lowDataMode] is on. */
    val effectiveMediaQuality: MediaQuality
        get() = if (lowDataMode) MediaQuality.Low else mediaQuality

    var enterKeyBehavior by mutableStateOf(
        EnterKeyBehavior.fromPreference(preferences.getString(ENTER_KEY_BEHAVIOR_KEY, null)),
    )
        private set

    var languageTag by mutableStateOf(preferences.getString(APP_LANGUAGE_TAG_KEY, null).orEmpty())
        private set

    fun updateDeveloperMode(enabled: Boolean) {
        developerMode = enabled
        host.persistHostSetting { putBoolean(DEVELOPER_MODE_KEY, enabled) }
    }

    fun updateStreamingDebugMode(enabled: Boolean) {
        streamingDebugMode = enabled
        host.persistHostSetting { putBoolean(STREAMING_DEBUG_MODE_KEY, enabled) }
    }

    fun updateForceIncognitoKeyboard(enabled: Boolean) {
        forceIncognitoKeyboard = enabled
        host.persistHostSetting { putBoolean(FORCE_INCOGNITO_KEYBOARD_KEY, enabled) }
    }

    /** Apply the file confirmation choice immediately and retain it across accounts and restarts. */
    fun updateAskBeforeOpeningFiles(enabled: Boolean) {
        askBeforeOpeningFiles = enabled
        host.persistHostSetting { putBoolean(ASK_BEFORE_OPENING_FILES_KEY, enabled) }
    }

    fun updateAllowChatScreenshotsInChats(enabled: Boolean) {
        allowChatScreenshotsInChats = enabled
        host.persistHostSetting { ChatScreenshotPreferences.editAllowChatScreenshots(this, enabled) }
        host.notifyAllowChatScreenshotsChanged(enabled)
    }

    fun updateThemeMode(mode: AppThemeMode) {
        themeMode = mode
        host.persistHostSetting { putString(THEME_MODE_KEY, mode.preferenceValue) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun updateFontScale(scale: AppFontScale) {
        if (fontScale == scale) return
        fontScale = scale
        val revision = ++fontScaleSaveRevision
        val attempt = host.beginHostPerformance(HostPerformanceOperationFfi.SETTINGS_SAVE)
        host.mutationsScope
            .launch(start = CoroutineStart.ATOMIC) {
                var reconciled = false
                try {
                    hostPreferenceCommitMutex.withLock {
                        var committed = false
                        var commitAttempted = false
                        try {
                            withContext(Dispatchers.IO) {
                                runCatchingCancellable {
                                    val editor = preferences.edit().putString(FONT_SCALE_KEY, scale.preferenceValue)
                                    commitAttempted = true
                                    completeHostPreferenceCommit(attempt) { editor.commit().also { committed = it } }
                                }.onFailure { attempt.failure() }
                            }
                        } finally {
                            // The dispatcher may discard a completed IO result on cancellation.
                            // Finalize the actual commit while still owning its serialization lock.
                            withContext(NonCancellable) {
                                if (committed) {
                                    durableFontScale = scale
                                } else {
                                    if (commitAttempted) {
                                        // A failed disk commit can still change SharedPreferences' memory map.
                                        withContext(Dispatchers.IO) {
                                            runCatching {
                                                preferences
                                                    .edit()
                                                    .putString(FONT_SCALE_KEY, durableFontScale.preferenceValue)
                                                    .commit()
                                            }
                                        }
                                    }
                                    restoreDurableFontScaleIfCurrent(revision, reportFailure = commitAttempted)
                                }
                                reconciled = true
                            }
                        }
                    }
                } finally {
                    if (!reconciled) {
                        // Cancellation before acquiring the mutex must wait for prior saves to settle.
                        withContext(NonCancellable) {
                            hostPreferenceCommitMutex.withLock {
                                restoreDurableFontScaleIfCurrent(revision, reportFailure = false)
                            }
                        }
                    }
                }
            }.invokeOnCompletion { cause ->
                if (cause is CancellationException) attempt.cancel()
            }
    }

    private fun restoreDurableFontScaleIfCurrent(
        revision: Long,
        reportFailure: Boolean,
    ) {
        if (revision != fontScaleSaveRevision) return
        fontScale = durableFontScale
        if (reportFailure) {
            host.presentTransient(R.string.font_size_save_failed, TransientNoticeKind.Information)
        }
    }

    fun updateAppFont(font: AppFont) {
        appFont = font
        host.persistHostSetting { putString(APP_FONT_KEY, font.preferenceValue) }
    }

    /**
     * Toggle one cell of the active account's auto-download matrix, persist it
     * immediately, and update the observable state so open bubbles re-gate.
     */
    fun setMediaAutoDownload(
        type: MediaAutoDownloadType,
        network: MediaAutoDownloadNetwork,
        enabled: Boolean,
    ) {
        val updated = mediaAutoDownloadMatrix.withToggle(type, network, enabled)
        if (updated == mediaAutoDownloadMatrix) return
        mediaAutoDownloadMatrix = updated
        // Don't persist to the shared "default" bucket when the active account's
        // hex can't be resolved yet (early bootstrap, or right after a switch
        // before refreshAccounts) — that silently diverges from the per-account
        // value. The in-memory matrix still updates so the UI reflects the toggle;
        // a later toggle once the account resolves persists it to the right bucket.
        val key = mediaAutoDownloadPrefKeyOrNull(host.activeAccountRef) ?: return
        host.persistHostSetting { editMediaAutoDownloadMatrix(this, key, updated) }
        host.refreshNativeAttachmentPermissions()
    }

    /**
     * Resets the active account's entire auto-download matrix to [MediaAutoDownloadMatrix.DEFAULT] in a single
     * preference transaction and one native permission refresh.
     */
    fun resetMediaAutoDownload() {
        val updated = MediaAutoDownloadMatrix.DEFAULT
        if (updated == mediaAutoDownloadMatrix) return
        mediaAutoDownloadMatrix = updated
        val key = mediaAutoDownloadPrefKeyOrNull(host.activeAccountRef) ?: return
        host.persistHostSetting { editMediaAutoDownloadMatrix(this, key, updated) }
        host.refreshNativeAttachmentPermissions()
    }

    fun updateEnterKeyBehavior(behavior: EnterKeyBehavior) {
        enterKeyBehavior = behavior
        host.persistHostSetting { putString(ENTER_KEY_BEHAVIOR_KEY, behavior.preferenceValue) }
    }

    /** Sets the clock system for every time label (#3602); Automatic follows Android and the region. */
    fun updateTimeFormat(format: TimeFormatPreference) {
        DateTimeFormatState.timeFormat = format
        host.persistHostSetting { putString(TIME_FORMAT_KEY, format.preferenceValue) }
    }

    /** Sets the numeric date order for compact date labels (#3602); Automatic follows the region. */
    fun updateDateFormat(format: DateFormatPreference) {
        DateTimeFormatState.dateFormat = format
        host.persistHostSetting { putString(DATE_FORMAT_KEY, format.preferenceValue) }
    }

    /**
     * Update the outgoing-media quality ceiling (image downscale/JPEG quality
     * and voice-note bitrate). Persists immediately so the selection survives
     * process death; the next send reads [mediaQuality] directly.
     */
    fun updateMediaQuality(quality: MediaQuality) {
        mediaQuality = quality
        host.persistHostSetting { putString(MEDIA_QUALITY_KEY, quality.preferenceValue) }
    }

    /** Persists the host-wide Low-data mode toggle without altering saved media or download rules. */
    fun updateLowDataMode(enabled: Boolean) {
        lowDataMode = enabled
        host.persistHostSetting { putBoolean(LOW_DATA_MODE_KEY, enabled) }
    }

    /**
     * Refreshes [mediaAutoDownloadMatrix] for the current active account.
     * Called whenever [activeAccountRef] changes so per-account toggles follow
     * an account switch, sign-out, or cold-start bind.
     */
    internal fun reloadMediaAutoDownloadMatrix() {
        mediaAutoDownloadMatrix = loadMediaAutoDownloadMatrix(host.activeAccountRef)
    }

    /**
     * Loads (or seeds) the matrix for [accountRef]. A never-before-seen account
     * is seeded from [MediaAutoDownloadMatrix.DEFAULT], migrating any value the
     * device still carries under the legacy 3-state key. The seeded matrix is
     * persisted so subsequent reads are stable.
     */
    internal fun loadMediaAutoDownloadMatrix(accountRef: String?): MediaAutoDownloadMatrix {
        val account = accountRef?.let { ref -> host.accountIdHex(ref) }
        val key = mediaAutoDownloadPrefKeyOrNull(accountRef)
        val stored = key?.let { preferences.getString(it, null) }
        return if (key != null && stored != null) {
            mediaAutoDownloadMatrixCache[key]?.takeIf { it.first == stored }?.second ?: run {
                // A background receipt can be the first reader after the upgrade.
                val initial = MediaAutoDownloadMatrix.fromPreference(stored)
                val parsed = migratedMediaAutoDownloadMatrix(preferences, key, initial)
                val cacheKey = if (parsed == initial) stored else parsed.toPreference()
                mediaAutoDownloadMatrixCache[key] = cacheKey to parsed
                parsed
            }
        } else {
            // Only consume the legacy global key once a real account is bound, so the migrated
            // value lands on the user's account rather than the transient pre-bootstrap bucket.
            val seeded = if (account != null) migratedDefaultMatrix() else MediaAutoDownloadMatrix.DEFAULT
            if (key != null) persistMediaAutoDownloadMatrix(preferences, key, seeded)
            seeded
        }
    }

    /**
     * One-time migration from the legacy [MEDIA_AUTO_DOWNLOAD_KEY] 3-state
     * policy: Always -> all cells ON, Never -> all cells OFF, WifiOnly
     * -> unmetered routes only. New accounts start with [MediaAutoDownloadMatrix.DEFAULT].
     */
    private fun migratedDefaultMatrix(): MediaAutoDownloadMatrix {
        val legacy = preferences.getString(MEDIA_AUTO_DOWNLOAD_KEY, null)
        if (legacy != null) preferences.edit().remove(MEDIA_AUTO_DOWNLOAD_KEY).apply()
        return when (legacy) {
            "always" -> allCellsMatrix(on = true)
            "never" -> allCellsMatrix(on = false)
            null -> MediaAutoDownloadMatrix.DEFAULT
            else -> MediaAutoDownloadMatrix.DEFAULT.independentRows()
        }
    }

    private fun allCellsMatrix(on: Boolean): MediaAutoDownloadMatrix {
        var matrix = MediaAutoDownloadMatrix(emptySet())
        for (type in MediaAutoDownloadType.entries) {
            for (network in MediaAutoDownloadNetwork.entries) {
                matrix = matrix.withToggle(type, network, on)
            }
        }
        return matrix
    }

    /** Check the account again after composition so a switch cannot consume another account’s notice. */
    internal fun consumeMobileDownloadNotice(accountRef: String): Boolean {
        if (accountRef != host.activeAccountRef) return false
        val key = mediaAutoDownloadPrefKeyOrNull(accountRef)
        return key != null && preferences.consumeMobileDownloadNotice(key)
    }

    // Null when the account hex can't be resolved, so the load and write paths
    // can decline to touch the shared "default" bucket.
    private fun mediaAutoDownloadPrefKeyOrNull(accountRef: String?): String? {
        val account = accountRef?.let { ref -> host.accountIdHex(ref) } ?: return null
        return "$MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX$account"
    }

    fun updateLanguageTag(tag: String) {
        val normalized = tag.trim()
        languageTag = normalized
        host.persistHostSetting { putString(APP_LANGUAGE_TAG_KEY, normalized) }
        applyApplicationLanguageTag(normalized)
    }

    internal companion object {
        const val TIME_FORMAT_KEY = "time_format"
        const val DATE_FORMAT_KEY = "date_format"
        private const val DEVELOPER_MODE_KEY = "developer_mode"
        private const val STREAMING_DEBUG_MODE_KEY = "streaming_debug_mode"
        private const val FORCE_INCOGNITO_KEYBOARD_KEY = "force_incognito_keyboard"
        private const val ASK_BEFORE_OPENING_FILES_KEY = "ask_before_opening_files"
        private const val THEME_MODE_KEY = "theme_mode"
        private const val FONT_SCALE_KEY = "font_scale"
        private const val APP_FONT_KEY = "app_font"
        private const val MEDIA_AUTO_DOWNLOAD_KEY = "media_auto_download"

        // Per-account matrix prefs (issue #407), keyed by accountIdHex (or a
        // "default" bucket when no account is bound). Distinct from the legacy
        // 3-state key, which this migrates from on first per-account load.
        const val MEDIA_AUTO_DOWNLOAD_MATRIX_KEY_PREFIX = "media_auto_download_matrix:"
        private const val MEDIA_QUALITY_KEY = "media_quality"
        private const val LOW_DATA_MODE_KEY = BandwidthSaverPolicy.LOW_DATA_MODE_KEY
        private const val ENTER_KEY_BEHAVIOR_KEY = "enter_key_behavior"
    }
}
