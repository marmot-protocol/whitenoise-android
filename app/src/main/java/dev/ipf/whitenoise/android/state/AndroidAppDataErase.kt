package dev.ipf.whitenoise.android.state

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.view.inspector.WindowInspector
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.genericNotificationShortcut
import dev.ipf.whitenoise.android.ui.common.clearOwnedSensitiveClipboardBeforeStorageClear
import dev.ipf.whitenoise.android.widget.ConversationWidgets

/**
 * Clears what Android keeps for White Noise once the app can finish its platform cleanup (#3661). Surfaces that
 * live outside the app's storage go first: owned sensitive clipboard contents, posted notifications, notification
 * channels, launcher shortcuts and the content shown in home-screen widgets. Then Android clears the app's storage as
 * Settings → Clear storage does: preferences, caches, files, databases, keystore entries and the cached push token.
 * Android stops the process once it has accepted, so this does not return in that case on a device.
 */
internal suspend fun clearAndroidAppData(
    context: Context,
    hasWindowFocus: () -> Boolean = ::hasFocusedEraseWindow,
    clearStorage: () -> Boolean = {
        context.getSystemService(ActivityManager::class.java)?.clearApplicationUserData() == true
    },
): DeviceEraseResult {
    AttachmentHandoffRuntime.retireAll(context)
    clearPlatformSurfaces(context)
    val clipboardReady = clearOwnedSensitiveClipboardBeforeStorageClear(context, hasWindowFocus)
    if (!clipboardReady) return DeviceEraseResult.AwaitingWindow
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        runCatching { AttachmentRemovalCursorStore(context.noBackupFilesDir).clearAll() }
    }
    return if (clearStorage()) DeviceEraseResult.Requested else DeviceEraseResult.Refused
}

/** Counts the focused activity or any of its modal windows in the app process. */
internal fun hasFocusedEraseWindow(): Boolean = WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }

/** Redacts Android-owned surfaces even if storage cleanup must wait for focus. */
private fun clearPlatformSurfaces(context: Context) {
    runCatching { NotificationManagerCompat.from(context).cancelAll() }
    runCatching { ConversationWidgets.redact(context) }
    runCatching { removeEveryShortcut(context) }
    runCatching { deleteEveryNotificationChannel(context) }
}

/**
 * Redacts and disables pinned shortcuts, which only the launcher can remove, and drops every other shortcut, after
 * forgetting what the Direct Share and pin refreshes last wrote.
 */
private fun removeEveryShortcut(context: Context) {
    ConversationShortcutWrites.forgetPublications()
    val flags =
        ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or
            ShortcutManagerCompat.FLAG_MATCH_CACHED or
            ShortcutManagerCompat.FLAG_MATCH_PINNED
    val shortcuts = ShortcutManagerCompat.getShortcuts(context, flags)
    val pinned = shortcuts.filter { it.isPinned }
    if (pinned.isNotEmpty()) {
        val redacted = pinned.map { genericNotificationShortcut(context, it) }
        runCatching { ConversationShortcutWrites.update(context, redacted) }
        ShortcutManagerCompat.disableShortcuts(context, pinned.map { it.id }, "")
    }
    ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    if (shortcuts.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, shortcuts.map { it.id })
}

/** Deletes every channel and channel group; a channel a running foreground service still uses is left to Android. */
private fun deleteEveryNotificationChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    manager.notificationChannels.forEach { channel ->
        runCatching { manager.deleteNotificationChannel(channel.id) }
    }
    manager.notificationChannelGroups.forEach { group ->
        runCatching { manager.deleteNotificationChannelGroup(group.id) }
    }
}
