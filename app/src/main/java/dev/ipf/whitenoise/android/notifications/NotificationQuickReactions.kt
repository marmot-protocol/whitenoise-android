package dev.ipf.whitenoise.android.notifications

import android.content.Context
import dev.ipf.whitenoise.android.ui.RecentEmojiPreferences

// A card offers up to six quick reactions, as text choices on Reply or, with a custom emoji, as picture chips.
// Android shows the chips that fit one row, so fewer than six may be visible.
internal const val MAX_NOTIFICATION_QUICK_REACTIONS = 6

internal fun notificationQuickReactionChoices(context: Context): List<String> =
    notificationQuickReactionChoices(RecentEmojiPreferences.loadQuickReactions(context))

internal fun notificationQuickReactionChoices(stored: List<String>): List<String> =
    stored
        .mapNotNull(::normalizeNotificationReaction)
        .distinct()
        .take(MAX_NOTIFICATION_QUICK_REACTIONS)
