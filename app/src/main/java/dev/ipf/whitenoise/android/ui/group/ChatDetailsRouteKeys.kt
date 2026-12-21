package dev.ipf.whitenoise.android.ui.group

/** Maps a lifted chat-details destination to its container-morph route key, or null when the details list owns it. */
internal fun ChatDetailsDestination?.detailsRouteKey(isDm: Boolean): String? =
    when (this) {
        ChatDetailsDestination.Relays -> "relays"
        ChatDetailsDestination.GroupInfo -> "group-info"
        ChatDetailsDestination.ChatSettings -> "chat-settings"
        ChatDetailsDestination.DmGroups -> if (isDm) "dm-groups" else null
        ChatDetailsDestination.GroupManagement -> if (!isDm) "group-management" else null
        ChatDetailsDestination.MediaServers -> if (!isDm) "media-servers" else null
        ChatDetailsDestination.NotificationSettings, null -> null
    }
