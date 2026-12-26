package dev.ipf.whitenoise.android.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.IMPORTANCE_LOW
import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.renameChannel

/** The dictation channel of earlier versions. Android hides its cards while locked, and no app can raise a channel. */
internal const val LEGACY_DICTATION_CHANNEL_ID = "composer_dictation"

/**
 * Creates the dictation channel once, then only keeps its name in the app's language.
 *
 * Android's default setting hides cards of silent channels on the lock screen, where the microphone may still be on
 * and Cancel has to stay in reach. The channel is therefore an ordinary one that makes no sound and no vibration
 * itself, because either would end up in the recording. It takes the place of the earlier silent channel and keeps
 * the original channel itself when the person set its importance. Copying a blocked importance onto a new channel
 * loses Android's user lock, so the first foreground notification can switch that new channel back on.
 */
internal fun ensureConversationDictationChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val name = context.getString(R.string.notification_channel_dictation)
    val description = context.getString(R.string.notification_channel_dictation_description)
    if (manager.renameChannel(ConversationDictationForegroundService.CHANNEL_ID, name, description)) return
    val earlier = manager.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)
    if (earlier != null && earlier.wasChosen()) {
        manager.renameChannel(earlier.id, name, description)
        return
    }
    manager.createNotificationChannel(
        NotificationChannel(
            ConversationDictationForegroundService.CHANNEL_ID,
            name,
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            this.description = description
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        },
    )
    if (earlier != null) manager.deleteNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)
}

/** False once the person turned dictation notifications off, also while only the earlier channel says so. */
internal fun conversationDictationChannelEnabled(manager: NotificationManager): Boolean {
    val channel =
        manager.getNotificationChannel(ConversationDictationForegroundService.CHANNEL_ID)
            ?: manager.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)
    return channel?.importance != NotificationManager.IMPORTANCE_NONE
}

/** A disabled or minimized channel can predate Android's explicit user-importance flag. */
private fun NotificationChannel.wasChosen(): Boolean = hasUserSetImportance() || importance < IMPORTANCE_LOW

/** All cards and the settings shortcut must use the same channel, including one retained across an upgrade. */
internal fun conversationDictationChannelId(context: Context): String {
    val manager = context.getSystemService(NotificationManager::class.java)
    val current = ConversationDictationForegroundService.CHANNEL_ID
    return manager?.getNotificationChannel(current)?.id
        ?: manager?.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)?.id
        ?: current
}
