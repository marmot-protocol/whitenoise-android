package dev.ipf.whitenoise.android.state

import android.content.Context
import android.net.ConnectivityManager
import android.os.PowerManager

/**
 * Pure evaluation of Android's system-wide Battery Saver and metered Data Saver rules for
 * automatic attachment downloads, matching [dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy]
 * and [dev.ipf.whitenoise.android.updates.automaticUpdateNetworkAllowed].
 *
 * Explicit user taps bypass this check; only unattended automatic downloads defer until
 * Battery Saver is turned off or Data Saver is lifted (or the device moves to an unmetered network).
 */
internal fun isSystemSaverRestrictingAutomaticDownloads(
    powerSaveMode: Boolean,
    activeNetworkMetered: Boolean,
    restrictBackgroundStatus: Int,
): Boolean =
    powerSaveMode ||
        (activeNetworkMetered && restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)

/** Reads Android's live Battery Saver and Data Saver state; failures default to unrestricted. */
internal fun Context.readSystemSaverRestrictingAutomaticDownloads(): Boolean =
    runCatching {
        val powerSave = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val metered = connectivity?.isActiveNetworkMetered == true
        val restrictStatus =
            connectivity?.restrictBackgroundStatus ?: ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        isSystemSaverRestrictingAutomaticDownloads(
            powerSaveMode = powerSave,
            activeNetworkMetered = metered,
            restrictBackgroundStatus = restrictStatus,
        )
    }.getOrDefault(false)

/** Callback-maintained OS Battery Saver / metered Data Saver gate for automatic attachment downloads. */
internal val WhiteNoiseAppState.systemSaverRestrictsAutoDownloads: Boolean
    get() = network.isSystemSaverRestrictingAutomaticDownloads()
