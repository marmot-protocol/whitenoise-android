package dev.ipf.whitenoise.android.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatUpgradeResources

/**
 * Android owns the old channel and its immutable settings. Copy the effective settings once to
 * an absent successor child. Keep the old channel for outstanding cards until ordinary cleanup.
 */
internal fun Context.copyUpgradedChannels(
    account: String,
    previous: String,
    current: String,
    routing: ConversationNotificationRouting,
    stillCurrent: () -> Boolean,
) {
    val epoch = NotificationChannelWriteGuard.captureEpoch()
    val old = conversationShortcutId(account, previous)
    val head = conversationShortcutId(account, current)
    if (old == null || head == null || old == head) return
    val manager = checkNotNull(getSystemService(NotificationManager::class.java))
    synchronized(UserEventNotificationGroup.mutationLock) {
        check(stillCurrent() && NotificationChannelWriteGuard.isCurrent(epoch, account, old))
        check(NotificationChannelWriteGuard.isCurrent(epoch, account, head))
        val matching = groupChannelShortcutIds(account, listOf(previous))
        val aliases = matching.associateWith { it.replaceFirst(old, head) }
        val channels = manager.notificationChannels
        val existing = channels.mapTo(hashSetOf()) { it.id }
        val previews = NotificationPreviewPreferences.mode(this).showsNames
        val replacements =
            channels.mapNotNull { source ->
                source.replacement(aliases, existing)?.let { source to it }
            }
        if (replacements.isNotEmpty()) {
            ChatUpgradeResources(this).remember(account, listOf(current), stillCurrent)
            val shortcuts = aliases.keys + aliases.values
            check(recordConversationChannelOwners(this, account, shortcuts, stillCurrent = stillCurrent))
        }
        // Persist scope before cloning. A replay must not mistake our copy for a user's legacy choice.
        routing.moveScopes(aliases, existing, stillCurrent)
        replacements.forEach { (source, replacement) ->
            val (id, parent, shortcut) = replacement
            val child = copyChild(source, id, parent, shortcut, previews)
            check(stillCurrent())
            manager.createNotificationChannel(child)
        }
    }
}

/** Restrict copying to known children under an existing parent, including the vibration suffix. */
private fun NotificationChannel.replacement(
    aliases: Map<String, String>,
    existing: Set<String>,
): Triple<String, String, String>? {
    val shortcut = conversationChannelShortcutId(this)
    val head = aliases[shortcut] ?: return null
    val parent = id.substringBefore(":conv:")
    val target = id.replaceFirst(":conv:$shortcut", ":conv:$head")
    return if (parent in existing && target !in existing) Triple(target, parent, head) else null
}

/** Reuse the source's effective vibration too, preserving changes made in Android settings. */
private fun Context.copyChild(
    source: NotificationChannel,
    id: String,
    parent: String,
    shortcut: String,
    previews: Boolean,
): NotificationChannel =
    NotificationChannel(id, if (previews) source.name else getString(R.string.app_name), source.importance).apply {
        setConversationId(parent, shortcut)
        description = if (previews) source.description else getString(R.string.notification_hidden_content)
        copyAlertingFrom(source, source, ConversationVibrationPattern.SYSTEM_DEFAULT)
    }
