package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.text.TextUtils
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.dismissalTime
import androidx.core.app.NotificationCompat.MessagingStyle.Message as CompatMessage

internal enum class NotificationMarkReadNotice(
    @StringRes val message: Int,
    @StringRes val cardMessage: Int = message,
) {
    DEVICE_LOCK(
        R.string.notification_action_device_unlock_required,
        R.string.notification_mark_read_device_unlock_short,
    ),
    APP_LOCK(
        R.string.notification_mark_read_app_unlock_required,
        R.string.notification_mark_read_app_unlock_short,
    ),
    ;

    companion object {
        /** The reason can be carried into a redacted rebuild without copying preview text. */
        const val EXTRA_REASON = "dev.ipf.whitenoise.android.notify.mark_read_notice"
        private const val EXTRA_BASE_SUBTEXT = "dev.ipf.whitenoise.android.notify.mark_read_base_subtext"
        private const val EXTRA_DISPLAY_PREFIX_LENGTH =
            "dev.ipf.whitenoise.android.notify.mark_read_display_prefix_length"

        /** Reads a recognized reason from a live notification payload. */
        fun read(notification: Notification): NotificationMarkReadNotice? {
            val reason = notification.extras.getString(EXTRA_REASON)
            return entries.firstOrNull { it.name == reason }
        }

        /** Puts the unlock instruction on the existing card using the text its template draws. */
        fun render(
            context: Context,
            notification: Notification,
            notice: NotificationMarkReadNotice?,
        ): Notification {
            if (notice == null) return notification
            val builder = Notification.Builder.recoverBuilder(context, notification.clone())
            val instruction = context.getText(notice.cardMessage)
            if (!decorateLatestMessage(builder, instruction)) setLegacySubtext(builder, notification, instruction)
            return builder.build().also {
                it.extras.putString(EXTRA_REASON, notice.name)
                it.publicVersion =
                    notification.publicVersion?.let { publicVersion ->
                        renderPublicVersion(context, publicVersion, notice)
                    }
            }
        }

        /**
         * Removes the reason, and the text it put on the public version, from a card being rebuilt from [live]
         * after its blocked message was removed.
         */
        fun clear(
            context: Context,
            builder: NotificationCompat.Builder,
            live: Notification,
        ) {
            if (read(live) == null) return
            builder.extras.remove(EXTRA_REASON)
            live.publicVersion?.let { builder.setPublicVersion(renderPublicVersion(context, it, notice = null)) }
        }

        /** Keeps the native style and its history, including any artwork row preceding the latest text row. */
        private fun decorateLatestMessage(
            builder: Notification.Builder,
            instruction: CharSequence,
        ): Boolean {
            val style = builder.style as? Notification.MessagingStyle ?: return false
            val messages = style.messages
            val newest = messages.lastOrNull()?.takeIf { it.dataUri == null } ?: return false
            val prefix = TextUtils.concat("[", instruction, "] ")
            val text = originalText(newest.text ?: "", newest.extras.getInt(EXTRA_DISPLAY_PREFIX_LENGTH))
            val display =
                Notification.MessagingStyle.Message(
                    TextUtils.concat(prefix, text),
                    newest.timestamp,
                    newest.senderPerson,
                )
            display.extras.putAll(newest.extras)
            display.extras.putInt(EXTRA_DISPLAY_PREFIX_LENGTH, prefix.length)

            // AOSP exposes the recovered style's backing list, so this retains all native style metadata.
            try {
                messages[messages.lastIndex] = display
            } catch (_: UnsupportedOperationException) {
                // A platform with a read-only list can still render the instruction through the public builder.
                val copy =
                    Notification
                        .MessagingStyle(style.user)
                        .setConversationTitle(style.conversationTitle)
                        .setGroupConversation(style.isGroupConversation)
                style.historicMessages.forEach(copy::addHistoricMessage)
                messages.forEachIndexed { index, message ->
                    copy.addMessage(if (index == messages.lastIndex) display else message)
                }
                builder.setStyle(copy)
            }
            return true
        }

        /** Strips the app's display prefix when the latest line becomes ordinary retained message text. */
        fun originalMessage(message: CompatMessage): CompatMessage {
            val prefixLength = message.extras.getInt(EXTRA_DISPLAY_PREFIX_LENGTH)
            if (prefixLength == 0) return message
            val text = originalText(message.text ?: "", prefixLength)
            return copiedMessage(message, replacement = null, displayText = text).also {
                it.extras.remove(EXTRA_DISPLAY_PREFIX_LENGTH)
            }
        }

        /** Removes a display prefix of [prefixLength] characters, or returns [text] when none was recorded. */
        private fun originalText(
            text: CharSequence,
            prefixLength: Int,
        ): CharSequence = if (prefixLength in 1..text.length) text.subSequence(prefixLength, text.length) else text

        /** Allows an already-posted pre-MessagingStyle card to use its original header. */
        private fun setLegacySubtext(
            builder: Notification.Builder,
            notification: Notification,
            instruction: CharSequence,
        ) {
            val extras = notification.extras
            val accountLabel =
                if (extras.containsKey(EXTRA_BASE_SUBTEXT)) {
                    extras.getCharSequence(EXTRA_BASE_SUBTEXT)
                } else {
                    extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
                }
            builder.setSubText(
                if (accountLabel.isNullOrEmpty()) instruction else TextUtils.concat(instruction, " · ", accountLabel),
            )
            builder.extras.putCharSequence(EXTRA_BASE_SUBTEXT, accountLabel)
        }

        /**
         * The version drawn on a lock screen that hides notification content. It shows the device instruction and
         * keeps chat details and App Lock out of sight. A lock screen that shows all content draws the private card,
         * which names either lock.
         */
        private fun renderPublicVersion(
            context: Context,
            notification: Notification,
            notice: NotificationMarkReadNotice?,
        ): Notification {
            val text = if (notice == DEVICE_LOCK) DEVICE_LOCK.message else R.string.notification_hidden_content
            val builder = Notification.Builder.recoverBuilder(context, notification.clone())
            return builder.setContentText(context.getText(text)).build()
        }
    }
}

/**
 * Keeps the unlock instruction when this post redraws the same newest message that [live] shows. A newer message
 * starts without it, and so does a card that no longer offers message actions.
 */
internal fun CardPublicationPlan.keepMarkReadNotice(live: Notification?) {
    val notice = live?.let(NotificationMarkReadNotice::read) ?: return
    if (messageActions == null || conversationCardMessageIdHex(live) != messageIdHex) return
    builder.extras.putString(NotificationMarkReadNotice.EXTRA_REASON, notice.name)
}

/** Rewrites just the signed action's live card, leaving the unread state and retry action intact. */
internal fun postMarkReadNotice(
    context: Context,
    action: NotificationAction,
    notice: NotificationMarkReadNotice,
): Boolean {
    val tag = action.notificationTag
    val id = action.notificationId
    val target = action.target
    val messageIdHex = target.messageIdHex ?: return false
    val key = NotificationDismissalKey(tag, id)
    val messageKey = LocalNotificationFormatter.conversationDismissalKey(target.accountRef, target.groupIdHex)
    val mentionKey = LocalNotificationFormatter.mentionDismissalKey(target.accountRef, target.groupIdHex)
    if (key != messageKey && key != mentionKey) return false

    return ConversationCardPostSynchronizer.withLock(tag, id, ConversationCardOp.MARK_READ_BLOCKED) {
        val publisher = LocalNotificationPresenter(context).publisher
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@withLock false
        val live = publisher.activeNotification(manager, tag, id) ?: return@withLock false
        if (messageIdHex != conversationCardMessageIdHex(live.notification)) return@withLock false
        if (NotificationMarkReadNotice.read(live.notification) == notice) return@withLock true
        val postedAt = dismissalTime(live)
        val updated =
            live.notification.clone().apply {
                this.extras.putString(NotificationMarkReadNotice.EXTRA_REASON, notice.name)
                this.extras.putLong(EXTRA_LEGACY_POST_TIME, postedAt)
                flags = flags or Notification.FLAG_ONLY_ALERT_ONCE
            }
        publisher.postNotificationSafely(
            NotificationManagerCompat.from(context),
            tag,
            id,
            updated,
            recordedAtMs = postedAt,
            mustBeLive = true,
        ) == NotificationCardWriteResult.WRITTEN
    }
}

/** Uses the toast as a fallback when Android has already removed or replaced the card. */
internal suspend fun surfaceMarkReadNotice(
    context: Context,
    action: NotificationAction,
    notice: NotificationMarkReadNotice,
) {
    if (!postMarkReadNotice(context, action, notice)) {
        showNotificationActionToast(context, notice.message)
    }
}
