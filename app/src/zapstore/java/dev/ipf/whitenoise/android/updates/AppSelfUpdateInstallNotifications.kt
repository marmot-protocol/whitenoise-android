package dev.ipf.whitenoise.android.updates

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.notifications.notificationPermissionGranted

/** Posts and clears user-facing self-update installer confirmation and failure notifications. */
internal object AppSelfUpdateInstallNotifications {
    private const val CONFIRMATION_TAG = "app_self_update_confirm"
    private const val CONFIRMATION_ID = 411
    private const val FAILURE_TAG = "app_self_update_failure"
    private const val FAILURE_ID = 412

    /** Posts a tap-to-continue notification when installer confirmation arrives in the background. */
    @SuppressLint("MissingPermission")
    fun showPendingConfirmation(
        context: Context,
        sessionId: Int,
        launchIntent: Intent,
    ): Boolean {
        if (!notificationPermissionGranted(context)) return false
        NotificationChannels.ensureChannels(context)
        val pendingIntent =
            PendingIntent.getActivity(
                context,
                sessionId,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            NotificationCompat
                .Builder(context, NotificationChannelSpec.APP_UPDATES.id)
                .setSmallIcon(R.drawable.ic_stat_whitenoise)
                .setContentTitle(context.getString(R.string.app_self_update_ready_title))
                .setContentText(context.getString(R.string.app_self_update_install))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
        NotificationManagerCompat.from(context).notify(CONFIRMATION_TAG, CONFIRMATION_ID, notification)
        return true
    }

    /** Clears any pending self-update confirmation notification. */
    fun cancelPendingConfirmation(context: Context) {
        NotificationManagerCompat.from(context).cancel(CONFIRMATION_TAG, CONFIRMATION_ID)
    }

    /** Posts a failure notification on the app-updates channel when a committed install fails. */
    @SuppressLint("MissingPermission")
    fun showInstallFailure(context: Context): Boolean {
        if (!notificationPermissionGranted(context)) return false
        NotificationChannels.ensureChannels(context)
        val body = context.getString(R.string.app_self_update_install_failed)
        val notification =
            NotificationCompat
                .Builder(context, NotificationChannelSpec.APP_UPDATES.id)
                .setSmallIcon(R.drawable.ic_stat_whitenoise)
                .setContentTitle(context.getString(R.string.app_self_update_error_title))
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setCategory(NotificationCompat.CATEGORY_ERROR)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
        NotificationManagerCompat.from(context).notify(FAILURE_TAG, FAILURE_ID, notification)
        return true
    }

    /** Clears any previous self-update failure notification. */
    fun cancelInstallFailure(context: Context) {
        NotificationManagerCompat.from(context).cancel(FAILURE_TAG, FAILURE_ID)
    }
}
