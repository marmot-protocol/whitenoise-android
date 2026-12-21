package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.text.TextUtils
import androidx.annotation.StringRes
import androidx.core.app.NotificationManagerCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.EXTRA_LEGACY_POST_TIME
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup.dismissalTime

internal enum class NotificationMarkReadNotice(
    @StringRes val message: Int,
    @StringRes val cardMessage: Int = message,
) {
    DEVICE_LOCK(R.string.notification_action_device_unlock_required),
    APP_LOCK(R.string.notification_mark_read_app_unlock_required, R.string.app_lock_prompt_title),
    ;

    companion object {
        /** The payload carries only a reason, so a private preview never needs to copy display text. */
        const val EXTRA_REASON = "dev.ipf.whitenoise.android.notify.mark_read_notice"
        private const val EXTRA_BASE_SUBTEXT = "dev.ipf.whitenoise.android.notify.mark_read_base_subtext"

        /** Reads a recognized reason from a live notification payload. */
        fun read(notification: Notification): NotificationMarkReadNotice? {
            val reason = notification.extras.getString(EXTRA_REASON)
            return entries.firstOrNull { it.name == reason }
        }

        /** Writes the status in the template header, keeping the account label and conversation content. */
        fun render(
            context: Context,
            notification: Notification,
            notice: NotificationMarkReadNotice?,
        ): Notification {
            if (notice == null) return notification
            val extras = notification.extras
            val accountLabel =
                if (extras.containsKey(EXTRA_BASE_SUBTEXT)) {
                    extras.getCharSequence(EXTRA_BASE_SUBTEXT)
                } else {
                    extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
                }
            val instruction = context.getText(notice.cardMessage)
            val subtext =
                if (accountLabel.isNullOrEmpty()) instruction else TextUtils.concat(instruction, " · ", accountLabel)
            return Notification
                .Builder
                .recoverBuilder(context, notification)
                .setSubText(subtext)
                .build()
                .also {
                    it.extras.putString(EXTRA_REASON, notice.name)
                    it.extras.putCharSequence(EXTRA_BASE_SUBTEXT, accountLabel)
                    it.publicVersion =
                        notification.publicVersion?.let { publicVersion ->
                            renderPublicVersion(context, publicVersion, notice)
                        }
                }
        }

        /** Shows the device instruction publicly while keeping App Lock and chat details private. */
        private fun renderPublicVersion(
            context: Context,
            notification: Notification,
            notice: NotificationMarkReadNotice,
        ): Notification {
            val text = if (notice == DEVICE_LOCK) DEVICE_LOCK.message else R.string.notification_hidden_content
            val builder = Notification.Builder.recoverBuilder(context, notification)
            return builder.setContentText(context.getText(text)).build()
        }
    }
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
    return ConversationCardPostSynchronizer.withLock(tag, id, ConversationCardOp.MARK_READ_BLOCKED) {
        val publisher = LocalNotificationPresenter(context).publisher
        val manager = context.getSystemService(NotificationManager::class.java) ?: return@withLock false
        val live = publisher.activeNotification(manager, tag, id) ?: return@withLock false
        val extras = live.notification.extras
        if (
            messageIdHex != conversationCardMessageIdHex(live.notification) ||
            target.accountRef != extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_ACCOUNT_REF) ||
            target.groupIdHex != extras.getString(LocalNotificationFormatter.EXTRA_DISMISS_GROUP_ID)
        ) {
            return@withLock false
        }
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
