package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat

/**
 * Returns a card posted by an earlier build that drew quick reactions in its own layout to Android's standard
 * conversation template.
 *
 * Two builds did so. The first replaced the expanded card with an image-choice layout, which hid Reply and Mark as
 * read, and stamped every conversation card with a copy of its routing target. The second drew custom-emoji reaction
 * rows in a decorated layout, which Android does not treat as a conversation, from rows it kept in extras. A rewrite
 * drops the layout and every extra that fed it, and the recovered builder rebuilds the conversation style from the
 * messages the card kept, so the card keeps its messages, actions, reply history and alert behavior. A card from the
 * second build offers no quick reactions until its next message, because its Reply took typed text only. Any other
 * custom view, such as the received-reaction body, is returned unchanged. Image choices still showing on an old card
 * keep reacting through the receiver's direct-value path and its current allowlist.
 */
internal fun withoutLegacyReactionRail(
    context: Context,
    notification: Notification,
): Notification {
    val extras = notification.extras
    val customLayout = LEGACY_REACTION_LAYOUT_EXTRAS.any(extras::containsKey)
    if (!customLayout && !extras.containsKey(LEGACY_EXTRA_FIXED_REACTION_TARGET)) return notification
    val standard =
        if (customLayout) {
            // The recovered builder resets group alert behavior to ALL, so a child card would alert for its group.
            NotificationCompat
                .Builder(context, notification)
                .setGroupAlertBehavior(notification.groupAlertBehavior)
                .setCustomBigContentView(null)
                .setRemoteInputHistory(extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY))
                .build()
                .withoutApi30RemoteInputHistoryItems()
        } else {
            notification.clone()
        }
    return standard.apply {
        LEGACY_REACTION_LAYOUT_EXTRAS.forEach(this.extras::remove)
        this.extras.remove(LEGACY_EXTRA_FIXED_REACTION_TARGET)
        this.extras.remove(LEGACY_EXTRA_QUICK_REACTION_TARGET)
    }
}

/** Marks a card whose expanded view is the earlier build's image-choice layout. */
internal const val LEGACY_EXTRA_EXPANDED_REACTION_CHOICES =
    "dev.ipf.whitenoise.android.notification.EXPANDED_REACTION_CHOICES"

/** The earlier build's copy of a card's routing target, read only by its image choices. */
internal const val LEGACY_EXTRA_FIXED_REACTION_TARGET = "dev.ipf.whitenoise.android.notification.FIXED_REACTION_TARGET"

/** The plain data the decorated layout's reaction rows were drawn from: choices, intents and artwork. */
internal const val LEGACY_EXTRA_QUICK_REACTION_CHIPS = "dev.ipf.whitenoise.android.notification.QUICK_REACTION_CHIPS"

/** The message the decorated layout's rows reacted to, written only beside [LEGACY_EXTRA_QUICK_REACTION_CHIPS]. */
internal const val LEGACY_EXTRA_QUICK_REACTION_TARGET = "dev.ipf.whitenoise.android.notification.QUICK_REACTION_TARGET"

/** The key an earlier decorated-layout build kept the drawn rows under, which crashed system_server (#4253). */
internal const val LEGACY_EXTRA_QUICK_REACTION_ROWS = "dev.ipf.whitenoise.android.notification.QUICK_REACTION_ROWS"

/** Each of these marks a card whose expanded view is an earlier build's own reaction layout. */
private val LEGACY_REACTION_LAYOUT_EXTRAS =
    listOf(
        LEGACY_EXTRA_EXPANDED_REACTION_CHOICES,
        LEGACY_EXTRA_QUICK_REACTION_CHIPS,
        LEGACY_EXTRA_QUICK_REACTION_ROWS,
    )
