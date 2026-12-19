package dev.ipf.whitenoise.android.notifications

import android.net.Uri
import java.util.Objects

/**
 * Destination-scoped data URI so building a replacement PendingIntent for a newer message or different
 * target kind cannot mutate a still-visible card's PendingIntent extras before the replacement posts.
 * The first path segment remains [notificationKey] so [NotificationNavigation.notificationKeyFrom] recovers it.
 */
internal fun notificationTargetUri(
    notificationKey: String,
    target: NotificationTarget,
): Uri =
    Uri
        .parse(NotificationNavigation.targetUriString(notificationKey))
        .buildUpon()
        .appendPath(target.kind.name.lowercase())
        .apply {
            target.messageIdHex?.takeIf(String::isNotBlank)?.let(::appendPath)
        }.build()

/** Destination-scoped request code matching [notificationTargetUri] so distinct destinations never collide. */
internal fun notificationTargetRequestCode(
    notificationKey: String,
    target: NotificationTarget,
): Int = Objects.hash(notificationKey, target.kind.name, target.messageIdHex)
