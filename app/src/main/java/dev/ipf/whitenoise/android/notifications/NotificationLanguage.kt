package dev.ipf.whitenoise.android.notifications

import android.app.NotificationManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationForegroundService
import dev.ipf.whitenoise.android.audio.VoiceNoteForegroundService
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackForegroundService
import dev.ipf.whitenoise.android.state.DOWNLOAD_CHANNEL_ID
import dev.ipf.whitenoise.android.state.LEGACY_DOWNLOAD_CHANNEL_ID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Renames this app's notification categories when the language they were written in is no longer current. Android
 * reports a new device language to it, and from API 33 also a new app language.
 */
internal class NotificationLanguage(
    private val context: Context,
    private val scope: CoroutineScope,
) : ComponentCallbacks {
    private var written = context.resources.configuration.locales

    /**
     * Call on Main when the app's or the device's language may have changed. Returns the renaming it started, or
     * null for an unchanged language.
     */
    fun refreshIfChanged(): Job? {
        val current = context.resources.configuration.locales
        if (current == written) return null
        written = current
        return scope.launch(Dispatchers.IO) { renameNotificationChannels(context) }
    }

    /** Checks the language after any configuration change of the application. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        refreshIfChanged()
    }

    /** Holds nothing that memory pressure could free. */
    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = Unit
}

/** A category outside [NotificationChannelSpec], created by the feature that posts on it. */
private class FeatureChannel(
    val id: String,
    @StringRes val name: Int,
    @StringRes val description: Int? = null,
)

private val featureChannels =
    listOf(
        FeatureChannel(
            BackgroundConnectionNotification.CHANNEL_ID,
            R.string.notification_channel_background_connection,
            R.string.notification_channel_background_connection_description,
        ),
        FeatureChannel(
            ConversationDictationForegroundService.CHANNEL_ID,
            R.string.notification_channel_dictation,
            R.string.notification_channel_dictation_description,
        ),
        FeatureChannel(
            TtsPlaybackForegroundService.CHANNEL_ID,
            R.string.notification_channel_read_aloud,
            R.string.notification_channel_read_aloud_description,
        ),
        FeatureChannel(VoiceNoteForegroundService.CHANNEL_ID, R.string.voice_row_recording),
        FeatureChannel(DOWNLOAD_CHANNEL_ID, R.string.media_downloading),
        FeatureChannel(LEGACY_DOWNLOAD_CHANNEL_ID, R.string.media_downloading),
    )

/**
 * Rewrites the category names Android stored in an earlier language. The text is read under the lock, so the last
 * of several quick changes wins. A category named after a chat or person is rewritten by that chat's next
 * notification, which knows the name, unless previews hide names and it carries only the category's own label.
 */
internal fun renameNotificationChannels(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    synchronized(UserEventNotificationGroup.mutationLock) {
        NotificationChannels.renameExisting(context, manager)
        featureChannels.forEach { channel ->
            manager.renameChannel(
                channel.id,
                context.getString(channel.name),
                channel.description?.let(context::getString),
            )
        }
        if (!NotificationPreviewPreferences.mode(context).showsNames) redactNotificationChannelNames(context)
    }
}

/**
 * Renames an existing category and reports whether there is one. Android keeps its id, its importance and every
 * sound or vibration the user chose.
 */
internal fun NotificationManager.renameChannel(
    id: String,
    name: String,
    description: String?,
): Boolean {
    val channel = getNotificationChannel(id) ?: return false
    if (channel.name?.toString() != name || channel.description != description) {
        channel.name = name
        channel.description = description
        createNotificationChannel(channel)
    }
    return true
}
