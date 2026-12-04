package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import androidx.core.graphics.drawable.toBitmap

/**
 * The top-left pixel of the conversation picture Android draws for [card]: the card's own large icon, or for a group
 * card, which carries none (#4719), the icon of the conversation shortcut the card names.
 */
internal fun conversationPicturePixel(
    context: Context,
    card: Notification,
): Int {
    val icon = card.getLargeIcon() ?: publishedShortcutIcon(context, checkNotNull(card.shortcutId) { "no shortcut" })
    return checkNotNull(icon.loadDrawable(context)) { "the conversation has no picture" }.toBitmap().getPixel(0, 0)
}

/** The icon of the published conversation shortcut [shortcutId], read from the platform record. */
internal fun publishedShortcutIcon(
    context: Context,
    shortcutId: String,
): Icon {
    val shortcut =
        context
            .getSystemService(ShortcutManager::class.java)
            .dynamicShortcuts
            .single { it.id == shortcutId }
    return ShortcutInfo::class.java.getMethod("getIcon").invoke(shortcut) as Icon
}
