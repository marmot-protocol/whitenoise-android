package dev.ipf.whitenoise.android.audio

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import dev.ipf.whitenoise.android.R

internal const val DICTATION_NOT_SENT_NOTIFICATION_TAG = "dictation-not-sent"

/**
 * Says that Send on the dictation card sent nothing, and where the dictation is. The card is gone by then and the app
 * is not in front, so its own notices would stay unread. Transcription may still run or fail afterwards, so it promises
 * the dictation and not the words. With [chatGone] the words are not in a chat either, only in the app. Names no
 * words, chat or account.
 */
internal fun notifyDictationNotSent(
    context: Context,
    chatGone: Boolean = false,
) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    ConversationDictationForegroundService.ensureChannel(context)
    val text = context.getString(if (chatGone) R.string.dictation_unsaved_text else R.string.dictation_not_sent_text)
    val notification =
        Notification
            .Builder(context, ConversationDictationForegroundService.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_whitenoise)
            .setContentTitle(context.getString(R.string.dictation_send_blocked))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openDictationAppIntent(context))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build()
    manager.notify(DICTATION_NOT_SENT_NOTIFICATION_TAG, DICTATION_RECOVERY_NOTIFICATION_ID, notification)
}

/** App Lock keeps the words on the phone, which looks like a sent message unless something says otherwise. */
internal fun Context.pasteUnsent(controller: ConversationDictationController) {
    controller.paste()
    notifyDictationNotSent(this)
}

/** The next dictation makes the note about an earlier one outdated. */
internal fun cancelDictationNotSent(context: Context) {
    context
        .getSystemService(NotificationManager::class.java)
        ?.cancel(DICTATION_NOT_SENT_NOTIFICATION_TAG, DICTATION_RECOVERY_NOTIFICATION_ID)
}
