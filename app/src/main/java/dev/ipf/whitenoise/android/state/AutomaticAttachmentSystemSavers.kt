package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.PowerManager

private const val LOW_BATTERY_FALLBACK_PERCENT = 15
private const val PERCENT_SCALE = 100

/**
 * Pure evaluation of Android's system-wide Battery Saver, low-battery, and metered Data Saver rules
 * for automatic attachment downloads, matching [dev.ipf.whitenoise.android.core.AvatarPreWarmPolicy]
 * and [dev.ipf.whitenoise.android.updates.automaticUpdateNetworkAllowed].
 *
 * Explicit user taps bypass this check; only unattended automatic downloads defer until
 * Battery Saver is turned off, battery recovers from low, or Data Saver is lifted (or the device
 * moves to an unmetered network).
 */
internal fun isSystemSaverRestrictingAutomaticDownloads(
    powerSaveMode: Boolean,
    activeNetworkMetered: Boolean,
    restrictBackgroundStatus: Int,
    batteryLow: Boolean = false,
): Boolean =
    powerSaveMode ||
        batteryLow ||
        (activeNetworkMetered && restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)

/** Reads Android's live low-battery flag from the sticky battery broadcast; failures default to false. */
internal fun Context.readBatteryLow(): Boolean =
    runCatching {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return false
        if (status.hasExtra(BatteryManager.EXTRA_BATTERY_LOW)) {
            return status.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
        }
        val charging =
            status.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0 ||
                status.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        !charging && level >= 0 && scale > 0 && (level * PERCENT_SCALE) / scale <= LOW_BATTERY_FALLBACK_PERCENT
    }.getOrDefault(false)

/** Reads Android's live Battery Saver, low-battery, and Data Saver state; failures default to unrestricted. */
internal fun Context.readSystemSaverRestrictingAutomaticDownloads(batteryLow: Boolean = readBatteryLow()): Boolean =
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
            batteryLow = batteryLow,
        )
    }.getOrDefault(false)

/** Callback-maintained OS Battery Saver / low-battery / metered Data Saver gate for automatic downloads. */
internal val WhiteNoiseAppState.systemSaverRestrictsAutoDownloads: Boolean
    get() = network.isSystemSaverRestrictingAutomaticDownloads()
