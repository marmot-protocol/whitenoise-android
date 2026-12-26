package dev.ipf.whitenoise.android.audio

import android.app.NotificationChannel
import android.app.NotificationManager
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
 * the importance chosen for that one. A choice to hide it on the lock screen cannot move, Android ignores that value
 * when an app creates a channel.
 */
internal fun ensureConversationDictationChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val name = context.getString(R.string.notification_channel_dictation)
    val description = context.getString(R.string.notification_channel_dictation_description)
    if (manager.renameChannel(ConversationDictationForegroundService.CHANNEL_ID, name, description)) return
    val earlier = manager.getNotificationChannel(LEGACY_DICTATION_CHANNEL_ID)
    manager.createNotificationChannel(
        NotificationChannel(
            ConversationDictationForegroundService.CHANNEL_ID,
            name,
            earlier?.chosenImportance() ?: NotificationManager.IMPORTANCE_DEFAULT,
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

/** The importance someone picked in Android's settings, or null for the silent one every version created before. */
private fun NotificationChannel.chosenImportance(): Int? {
    val chosen = hasUserSetImportance() || importance < NotificationManager.IMPORTANCE_LOW
    return importance.takeIf { chosen }
}
