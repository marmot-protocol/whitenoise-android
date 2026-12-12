package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.ipf.whitenoise.android.R

private const val REPLY_LOG_TAG_LENGTH = 16

/** Completes SystemUI RemoteInput lifetimes while preserving the live card's generation. */
internal class NotificationReplyCompletion(
    private val context: Context,
    private val publisher: NotificationCardPublisher,
) {
    /** Re-posts the live card with RemoteInput history to clear API 34+ direct-reply lifetime extension. */
    @SuppressLint("MissingPermission")
    fun markDirectReplyHandled(
        notificationTag: String,
        notificationId: Int,
        replyText: String,
        repliedMessageIdHex: String? = null,
    ): Boolean = markRemoteInputHandled(notificationTag, notificationId, repliedMessageIdHex, replyText)

    /** Clears a reaction chip's direct-reply lifetime extension only while the live card matches. */
    internal fun markReactionHandledIfSameGeneration(
        notificationTag: String,
        notificationId: Int,
        reactedMessageIdHex: String?,
        reaction: String,
    ): Boolean = markRemoteInputHandled(notificationTag, notificationId, reactedMessageIdHex, reaction)

    /** Re-posts the live card after terminal failure, stamping [failureNotice] into RemoteInput history. */
    @SuppressLint("MissingPermission")
    fun markDirectReplyFailed(
        notificationTag: String,
        notificationId: Int,
        repliedMessageIdHex: String?,
        failureNotice: String,
    ): Boolean =
        repostRemoteInputHistory(
            notificationTag = notificationTag,
            notificationId = notificationId,
            op = ConversationCardOp.MARK_REPLY_FAILED,
            expectedMessageIdHex = repliedMessageIdHex,
            requireMessageMatch = true,
            localOnly = false,
            logLabel = "reply-failed",
        ) { failureNotice }

    private fun markRemoteInputHandled(
        notificationTag: String,
        notificationId: Int,
        expectedMessageIdHex: String?,
        handledText: String,
    ): Boolean =
        repostRemoteInputHistory(
            notificationTag = notificationTag,
            notificationId = notificationId,
            op = ConversationCardOp.MARK_REPLY_HANDLED,
            expectedMessageIdHex = expectedMessageIdHex,
            requireMessageMatch = expectedMessageIdHex != null,
            localOnly = true,
            logLabel = "remote-input-handled",
        ) { live -> resolvedRemoteInputHistoryText(live, handledText) }

    @Suppress("LongParameterList")
    @SuppressLint("MissingPermission")
    private fun repostRemoteInputHistory(
        notificationTag: String,
        notificationId: Int,
        op: ConversationCardOp,
        expectedMessageIdHex: String?,
        requireMessageMatch: Boolean,
        localOnly: Boolean,
        logLabel: String,
        historyText: (Notification) -> String,
    ): Boolean =
        ConversationCardPostSynchronizer.withLock(notificationTag, notificationId, op) {
            val active =
                runCatching {
                    context
                        .getSystemService(NotificationManager::class.java)
                        ?.activeNotifications
                        ?.firstOrNull { it.tag == notificationTag && it.id == notificationId }
                }.getOrNull() ?: return@withLock false
            if (
                requireMessageMatch &&
                !shouldCancelRepliedConversationCard(
                    expectedMessageIdHex,
                    conversationCardMessageIdHex(active.notification),
                )
            ) {
                return@withLock false
            }
            if (op == ConversationCardOp.MARK_REPLY_HANDLED) {
                ConversationCardPostSynchronizer.awaitTestBarrier(
                    op,
                    ConversationCardBarrier.AFTER_READ,
                    notificationTag,
                    notificationId,
                )
            }
            runCatching {
                val resolved =
                    NotificationCompat
                        .Builder(context, active.notification)
                        .apply {
                            extras.remove(Notification.EXTRA_REMOTE_INPUT_HISTORY)
                            extras.remove(EXTRA_REMOTE_INPUT_HISTORY_ITEMS)
                        }.setRemoteInputHistory(arrayOf(historyText(active.notification)))
                        .apply { if (localOnly) setLocalOnly(true) }
                        .setSilent(true)
                        .setOnlyAlertOnce(true)
                        .build()
                        .withoutApi30RemoteInputHistoryItems()
                val written =
                    publisher.postNotificationSafely(
                        NotificationManagerCompat.from(context),
                        notificationTag,
                        notificationId,
                        resolved,
                        mustBeLive = true,
                    ) == NotificationCardWriteResult.WRITTEN
                if (written) {
                    notificationDebug {
                        "$logLabel re-post tag=${notificationTag.take(REPLY_LOG_TAG_LENGTH)} id=$notificationId"
                    }
                }
                written
            }.getOrDefault(false)
        }

    /** Masks outgoing RemoteInput history whenever message text is hidden (e.g. Name-only or redacted cards). */
    private fun resolvedRemoteInputHistoryText(
        liveNotification: Notification,
        handledText: String,
    ): String {
        val extras = liveNotification.extras
        val allowed =
            NotificationPreviewPreferences.mode(context).showsMessageText &&
                !extras.getBoolean(NotificationPreviewPreferences.EXTRA_HIDDEN) &&
                !extras.getBoolean(EXTRA_CONTENT_REDACTED) &&
                extras.getBoolean(NotificationPreviewPreferences.EXTRA_MESSAGE_TEXT, true)
        return if (allowed) handledText else context.getString(R.string.message_status_sent)
    }
}
