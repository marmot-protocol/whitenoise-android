package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import kotlinx.coroutines.launch

/**
 * Host-owned Low-data mode policy.
 *
 * Disabled by default so standard behavior is unchanged. When enabled from Settings -> Data Usage,
 * Low-data mode overlays a non-destructive bandwidth-saving ceiling without erasing the user's
 * saved auto-download matrix or media quality choice:
 * - Pauses automatic attachment, GIPHY, and public JPEG preview downloads (manual taps still work).
 * - Caps effective outgoing photo, voice-note, and camera-video quality to [MediaQuality.Low].
 * - Disables speculative background avatar pre-warming (visible avatars still load on demand).
 * - Defers automatic background Zapstore update checks (manual Check now still works).
 */
internal object BandwidthSaverPolicy {
    internal const val HOST_PREFERENCES_NAME = "whitenoise"
    internal const val LOW_DATA_MODE_KEY = "low_data_mode"

    /**
     * Reads whether Low-data mode is currently active, preferring the live initialized
     * [WhiteNoiseAppState] and falling back to persisted host preferences without cold-starting
     * the runtime (for background workers and camera capture).
     */
    fun isLowDataModeEnabled(context: Context): Boolean {
        val appContext = context.applicationContext
        val live = (appContext as? WhiteNoiseApplication)?.initializedAppState()?.lowDataMode
        if (live != null) return live
        return runCatching {
            appContext
                .getSharedPreferences(HOST_PREFERENCES_NAME, Context.MODE_PRIVATE)
                .getBoolean(LOW_DATA_MODE_KEY, false)
        }.getOrDefault(false)
    }
}

/** Whether Low-data mode is currently enabled in host settings. */
internal val WhiteNoiseAppState.lowDataMode: Boolean
    get() = settings.lowDataMode

/** Returns the user's saved [MediaQuality] preference, unaffected by any Low-data mode ceiling. */
internal fun WhiteNoiseAppState.savedMediaQuality(): MediaQuality = settings.mediaQuality

/** Returns whether automatic attachment downloads are paused for [accountRef], including Low-data mode. */
internal fun WhiteNoiseAppState.isAutomaticDownloadPausedForAccount(accountRef: String): Boolean =
    settings.lowDataMode || attachmentDownloadIntents.isAutomaticPaused(accountRef)

/**
 * Toggles Low-data mode, refreshes native automatic-download permissions, and cancels queued
 * automatic attachment downloads across signed-in accounts when enabling.
 */
internal fun WhiteNoiseAppState.updateLowDataMode(enabled: Boolean) {
    if (settings.lowDataMode == enabled) return
    settings.updateLowDataMode(enabled)
    refreshNativeAttachmentPermissions()
    if (enabled) {
        val targets =
            buildSet {
                activeAccountRef?.let(::add)
                accounts.filterNot { it.signedOut }.mapTo(this) { it.label }
            }
        targets.forEach { accountRef ->
            downloads.attachmentDownloadGate.cancelQueuedAutomatic(accountRef)
        }
        if (targets.isNotEmpty()) {
            mutationsScope.launch {
                targets.forEach { accountRef ->
                    AttachmentDownloadWorker.cancelQueuedAutomatic(appContext, accountRef)
                }
            }
        }
    }
}
