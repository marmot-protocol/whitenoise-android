package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/** Android 12 and below allow notifications without a runtime permission. */
internal fun notificationPermissionGranted(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean {
    if (sdkInt < Build.VERSION_CODES.TIRAMISU) return true
    return notificationPermissionGranted(
        sdkInt = sdkInt,
        runtimePermissionGranted =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED,
    )
}

/**
 * Whether Android shows this app's notifications: the permission is granted and the user has not switched White Noise's
 * notifications off in system settings. Below Android 13 that switch is the only refusal, and posts made while it is
 * off are dropped without an error.
 */
internal fun notificationsAllowed(context: Context): Boolean =
    notificationPermissionGranted(context) && NotificationManagerCompat.from(context).areNotificationsEnabled()

internal fun notificationPermissionGranted(
    sdkInt: Int,
    runtimePermissionGranted: Boolean,
): Boolean = sdkInt < Build.VERSION_CODES.TIRAMISU || runtimePermissionGranted
