package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi

internal const val MAX_NOTIFICATION_MESSAGE_HISTORY = 25
internal const val CARRIED_NOTIFICATION_MESSAGE_HISTORY_CAP = MAX_NOTIFICATION_MESSAGE_HISTORY - 1
internal const val MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS = 1_000

internal const val CONVERSATION_SHORTCUT_PREFIX = "conversation-"

internal data class NotificationPostDecision(
    val channelId: String,
    val importance: ChannelImportance,
    val category: String,
    val style: NotificationStyleChoice,
    val actions: List<NotificationActionKind>,
    val historyCap: Int,
) {
    /** A channel that cannot make sound must not take the audible alert budget from a later message. */
    val cannotAlert: Boolean get() = importance == ChannelImportance.LOW
}

internal sealed class NotificationStyleChoice {
    object Plain : NotificationStyleChoice()

    object Messaging : NotificationStyleChoice()

    data class InviteWithExtras(
        val accountRef: String,
        val groupIdHex: String,
    ) : NotificationStyleChoice()
}

internal fun decideNotificationPost(
    update: NotificationUpdateFfi,
    canPost: Boolean,
    formatterReturnedContent: Boolean,
    spec: NotificationChannelSpec = NotificationChannelSpec.forUpdate(update),
): NotificationPostDecision? {
    if (!formatterReturnedContent || !canPost) return null

    val style =
        when {
            spec == NotificationChannelSpec.REACTIONS -> NotificationStyleChoice.Plain
            update.trigger == NotificationTriggerFfi.NEW_MESSAGE -> NotificationStyleChoice.Messaging
            update.trigger == NotificationTriggerFfi.GROUP_INVITE && update.groupIdHex.isNotBlank() ->
                NotificationStyleChoice.InviteWithExtras(update.accountRef, update.groupIdHex)
            else -> NotificationStyleChoice.Plain
        }

    return NotificationPostDecision(
        channelId = spec.id,
        importance = spec.importance,
        category = categoryFor(update.trigger),
        style = style,
        actions =
            when (style) {
                NotificationStyleChoice.Messaging ->
                    listOf(
                        NotificationActionKind.REPLY,
                        NotificationActionKind.MARK_READ,
                    )
                else -> emptyList()
            },
        historyCap =
            when (style) {
                NotificationStyleChoice.Messaging -> CARRIED_NOTIFICATION_MESSAGE_HISTORY_CAP
                else -> 0
            },
    )
}

internal fun <T> capNotificationHistory(
    history: List<T>,
    historyCap: Int,
): List<T> = history.takeLast(historyCap.coerceAtLeast(0))

internal fun boundedNotificationMessageText(text: CharSequence): String {
    val value = text.toString()
    if (value.codePointCount(0, value.length) <= MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS) return value
    val endIndex = value.offsetByCodePoints(0, MAX_NOTIFICATION_MESSAGE_BODY_CODE_POINTS)
    return value.substring(0, endIndex)
}

/**
 * How many conversation shortcuts must go before [shortcutId] can be published, counting every dynamic shortcut in
 * [dynamicShortcutIds] and the [manifestShortcutCount] manifest shortcuts against the per-activity [maxShortcuts] cap.
 * Republishing an existing id needs no room.
 */
internal fun conversationShortcutPruneCount(
    dynamicShortcutIds: Set<String>,
    manifestShortcutCount: Int,
    maxShortcuts: Int,
    shortcutId: String,
): Int {
    if (shortcutId in dynamicShortcutIds) return 0
    return (dynamicShortcutIds.size + manifestShortcutCount - maxShortcuts + 1).coerceAtLeast(0)
}

internal fun conversationShortcutRemovalOrder(
    existingShortcutIds: Set<String>,
    lastUsed: Map<String, Long>,
    protectedShortcutId: String,
): List<String> =
    existingShortcutIds
        .filterNot { it == protectedShortcutId }
        .sortedWith(
            compareBy<String> { lastUsed[it] ?: Long.MIN_VALUE }
                .thenBy { it },
        )

internal fun shouldDismissInvite(
    extraAccountRef: String?,
    extraGroupIdHex: String?,
    accountRef: String,
    groupIdHex: String,
): Boolean {
    if (accountRef.isBlank() || groupIdHex.isBlank()) return false
    return extraAccountRef == accountRef && extraGroupIdHex == groupIdHex
}

/** Whether this platform card is an invite owned by the requested account and group. */
internal fun StatusBarNotification.matchesInvite(
    accountRef: String,
    groupIdHex: String,
): Boolean {
    val extras = notification.extras ?: return false
    return shouldDismissInvite(
        extraAccountRef = extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF),
        extraGroupIdHex = extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID),
        accountRef = accountRef,
        groupIdHex = groupIdHex,
    )
}

/**
 * What a silent or replacing post finds on its live same-key card: the card generation to rewrite while the card
 * still shows this message, the channel a card for this message or invite already uses, and whether a replacement
 * lost the card to a different message.
 */
internal data class LiveCardRewriteTarget(
    val generation: String?,
    val existingChannel: String?,
    val replacementHasChanged: Boolean,
)

/** Reads [card], the live card under [update]'s key, for a silent or replacing post. */
internal fun liveCardRewriteTarget(
    update: NotificationUpdateFfi,
    card: StatusBarNotification?,
    replaceCurrentMessage: Boolean,
): LiveCardRewriteTarget {
    val messageId =
        card
            ?.notification
            ?.extras
            ?.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX)
    val showsThisMessage = card != null && messageId == update.messageIdHex
    val matchesThisEvent =
        if (update.trigger == NotificationTriggerFfi.GROUP_INVITE) {
            card?.matchesInvite(update.accountRef, update.groupIdHex) == true
        } else {
            showsThisMessage
        }
    return LiveCardRewriteTarget(
        generation =
            card
                ?.takeIf { showsThisMessage }
                ?.notification
                ?.extras
                ?.getString(UserEventNotificationGroup.EXTRA_GENERATION)
                ?.takeIf(String::isNotBlank),
        existingChannel = card?.takeIf { matchesThisEvent }?.notification?.channelId,
        replacementHasChanged = replaceCurrentMessage && card != null && !showsThisMessage,
    )
}

internal fun conversationCardMessageIdHex(notification: Notification?): String? =
    notification
        ?.extras
        ?.getString(LocalNotificationFormatter.EXTRA_CONVERSATION_CARD_MESSAGE_ID_HEX)
        ?.takeIf { it.isNotBlank() }

// Cancel the replied card only when its stamped latest-message id still matches
// the replied action target. Fail closed to data loss when either id is absent.
internal fun shouldCancelRepliedConversationCard(
    repliedMessageIdHex: String?,
    liveCardMessageIdHex: String?,
): Boolean {
    val replied = repliedMessageIdHex?.takeIf { it.isNotBlank() } ?: return false
    val live = liveCardMessageIdHex?.takeIf { it.isNotBlank() } ?: return false
    return replied == live
}

private fun categoryFor(trigger: NotificationTriggerFfi): String =
    when (trigger) {
        NotificationTriggerFfi.NEW_MESSAGE -> NotificationCompat.CATEGORY_MESSAGE
        NotificationTriggerFfi.GROUP_INVITE -> NotificationCompat.CATEGORY_EVENT
        NotificationTriggerFfi.REMOVED_FROM_GROUP,
        NotificationTriggerFfi.MADE_ADMIN,
        NotificationTriggerFfi.REMOVED_AS_ADMIN,
        -> NotificationCompat.CATEGORY_EVENT
    }
