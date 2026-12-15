package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.content.Context
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.chats.chatReadIcon

/**
 * Rebuilds generic OS cards from allowlisted routing fields, never from a recovered rich builder.
 *
 * Alerting carries over from [original] as two separate facts. `FLAG_ONLY_ALERT_ONCE` is copied as it is, and
 * [silent] defaults to whether the original was built silent, so a rewrite of a live card that kept its
 * heads-up eligibility keeps it too. An explicit `silent = true` also silences the card's group alerting, which
 * only a rewrite that must not alert at all, such as the preview-toggle scrub, should ask for.
 */
internal fun notificationWithoutPreview(
    context: Context,
    original: Notification,
    silent: Boolean = original.wasBuiltSilent(),
    shortcut: ShortcutInfoCompat? = null,
): Notification {
    val builder =
        NotificationCompat
            .Builder(context, original.channelId)
            .setSmallIcon(R.drawable.ic_stat_whitenoise)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notification_hidden_content))
            .setContentIntent(original.contentIntent)
            .setDeleteIntent(original.deleteIntent)
            .setCategory(original.category)
            .setPriority(original.priority)
            .setWhen(original.`when`)
            .setShowWhen(original.extras.getBoolean(Notification.EXTRA_SHOW_WHEN, true))
            .setAutoCancel(original.flags and Notification.FLAG_AUTO_CANCEL != 0)
            .setLocalOnly(original.flags and Notification.FLAG_LOCAL_ONLY != 0)
            .setNumber(original.number)
            .setGroup(original.group)
            .setGroupAlertBehavior(original.groupAlertBehavior)
            .setSortKey(original.sortKey)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(silent || original.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            .setSilent(silent)
            .setAllowSystemGeneratedContextualActions(false)
            .addExtras(previewRoutingExtras(original))
    preserveGenericConversation(context, original, builder, shortcut)
    addSafeNotificationActions(context, original, builder)
    return builder.build().also { it.publicVersion = genericPublicVersion(context, original) }
}

/**
 * Re-adds only the background Mark read action, rebuilt with the shared open envelope, never the
 * rich card's other actions.
 */
private fun addSafeNotificationActions(
    context: Context,
    original: Notification,
    builder: NotificationCompat.Builder,
) {
    original.actions.orEmpty().forEach { action ->
        if (
            action.semanticAction == NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ &&
            action.remoteInputs.isNullOrEmpty()
        ) {
            builder.addAction(
                NotificationCompat.Action
                    .Builder(
                        chatReadIcon(markRead = true),
                        context.getString(R.string.chat_row_action_mark_read),
                        action.actionIntent,
                    ).setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                    .setShowsUserInterface(false)
                    .setAllowGeneratedReplies(false)
                    // On Android 12 and later a locked device must unlock before the action runs.
                    .setAuthenticationRequired(true)
                    .build(),
            )
        }
    }
}

private fun genericPublicVersion(
    context: Context,
    original: Notification,
): Notification =
    NotificationCompat
        .Builder(context, original.channelId)
        .setSmallIcon(R.drawable.ic_stat_whitenoise)
        .setContentTitle(context.getString(R.string.app_name))
        .setContentText(context.getString(R.string.notification_hidden_content))
        .setWhen(original.`when`)
        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        .build()

private fun previewRoutingExtras(original: Notification): Bundle =
    Bundle().apply {
        listOf(
            UserEventNotificationGroup.EXTRA_GENERATION,
            LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF,
            LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID,
            LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX,
        ).forEach { key -> original.extras.getString(key)?.let { putString(key, it) } }
        putBoolean(
            UserEventNotificationGroup.EXTRA_CHILD,
            original.extras.getBoolean(UserEventNotificationGroup.EXTRA_CHILD),
        )
        if (original.extras.containsKey(UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME)) {
            putLong(
                UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME,
                original.extras.getLong(UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME),
            )
        }
        putBoolean(EXTRA_CONTENT_REDACTED, true)
        putBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN, true)
        original.extras.getString(NotificationPreviewPreferences.EXTRA_SESSION)?.let {
            putString(NotificationPreviewPreferences.EXTRA_SESSION, it)
        }
        putBoolean(
            NotificationPreviewPreferences.EXTRA_ALLOWED,
            original.extras.getBoolean(NotificationPreviewPreferences.EXTRA_ALLOWED),
        )
        if (original.extras.containsKey(NotificationPreviewPreferences.EXTRA_REVISION)) {
            putLong(
                NotificationPreviewPreferences.EXTRA_REVISION,
                original.extras.getLong(NotificationPreviewPreferences.EXTRA_REVISION),
            )
        }
        putBoolean(
            NotificationPreviewPreferences.EXTRA_CORRECTION,
            original.extras.getBoolean(NotificationPreviewPreferences.EXTRA_CORRECTION),
        )
    }

/** Keep Android conversation/DND classification using only generic text and an opaque shortcut. */
private fun preserveGenericConversation(
    context: Context,
    original: Notification,
    builder: NotificationCompat.Builder,
    shortcut: ShortcutInfoCompat?,
) {
    if (NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(original) == null) return
    val name = context.getString(R.string.app_name)
    val person = Person.Builder().setName(name).build()
    builder.setStyle(
        NotificationCompat
            .MessagingStyle(person)
            .setGroupConversation(false)
            .addMessage(context.getString(R.string.notification_hidden_content), original.`when`, person),
    )
    original.shortcutId?.takeIf(::isConversationShortcutId)?.let { id ->
        if (redactNotificationShortcut(context, id, shortcut)) builder.setShortcutId(id)
    }
}

/**
 * Whether this child card was built with `setSilent(true)`.
 *
 * AndroidX applies `setSilent` at build time by moving a non-summary card to GROUP_ALERT_SUMMARY and clearing
 * its sound and vibration, so that group behavior on a child is the only trace left on the built card.
 * A presenter child card otherwise carries GROUP_ALERT_CHILDREN, or GROUP_ALERT_ALL when a contact rewrite
 * rebuilt it from a recovered builder, so SUMMARY on a child is unambiguous.
 */
internal fun Notification.wasBuiltSilent(): Boolean =
    groupAlertBehavior == Notification.GROUP_ALERT_SUMMARY &&
        flags and Notification.FLAG_GROUP_SUMMARY == 0

/**
 * Marks one write as quiet without withdrawing a heads-up banner that the same key is already showing.
 *
 * `setSilent(true)` moves a child card to GROUP_ALERT_SUMMARY, and SystemUI stops treating a card with that
 * behavior as eligible for heads-up, so it removes a banner that is still up for the key. For an update of a
 * posted card `FLAG_ONLY_ALERT_ONCE` alone already stops sound, vibration and a repeat banner, so a write over
 * a [liveCard] that can still show a banner sets only that flag and copies the live sort key, leaving the
 * card's group behavior and rank as they are. A live card that was itself built silent never showed a banner,
 * so it stays silent rather than becoming newly eligible to show one.
 *
 * With no live card nothing would honour `FLAG_ONLY_ALERT_ONCE`, since the platform only mutes updates, so the
 * write keeps `setSilent` and a card the user already swiped away cannot ring a second time. A write that
 * replaces the current message has never set it when there is no live card. Over a live card that was built
 * silent, the write stays silent whether or not it replaces the message, because that card never alerted and
 * a late correction must not make it newly eligible to. The decision belongs at the final write, where
 * [liveCard] is read under the card lock. A swipe landing between that read and the platform post can still
 * let one write ring, a window of milliseconds that no flag choice closes. A caller that has just cancelled
 * the card itself passes no [liveCard], since the platform applies a cancel asynchronously and the listed card
 * is about to disappear.
 */
internal fun NotificationCompat.Builder.quietWrite(
    replaceCurrentMessage: Boolean,
    notificationId: Int,
    liveCard: Notification?,
): NotificationCompat.Builder {
    val silent = if (liveCard != null) liveCard.wasBuiltSilent() else !replaceCurrentMessage
    return setOnlyAlertOnce(true)
        .setSortKey(
            liveCard?.sortKey?.takeIf(String::isNotEmpty)
                ?: UserEventNotificationGroup.attentionSortKey(notificationId, silent = true),
        ).setSilent(silent)
}
