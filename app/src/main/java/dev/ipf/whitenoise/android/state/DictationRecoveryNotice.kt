package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.notifyDictationNotSent

/** False while another app or App Lock covers this one, so nobody could read a notice before it disappears. */
internal val AppConversationDictationHost.dictationNoticeReadable: Boolean
    get() = appInForeground && !appLockScreenVisible && !appLockEvaluationPending

/**
 * Says that a dictated message was not sent. [cause] is spoken by accessibility services. Outside the app a
 * notification says it too, because the person who tapped Send on the card sees no notice of ours there. With
 * [chatGone] it sends nobody to a chat that no longer has the words.
 */
internal fun AppConversationDictationHost.presentDictationSendBlocked(
    context: Context,
    cause: AppText?,
    chatGone: Boolean = false,
) {
    notices.publishDictationSendBlocked(cause)
    if (!dictationNoticeReadable) notifyDictationNotSent(context, chatGone)
}

/**
 * Tells someone who is looking at another part of the app that a recording waits for Retry or Discard in its chat. The
 * caller knows that they are not in that chat, which shows it itself. With [chatGone] there is no chat to go to, only
 * words to copy. Returns false while the app is not in front, so it can be said on the next return.
 */
internal fun AppConversationDictationHost.presentDictationRecoveryElsewhere(chatGone: Boolean = false): Boolean {
    if (!dictationNoticeReadable) return false
    notices.publish(
        title = AppText.Resource(if (chatGone) R.string.dictation_unsaved_title else R.string.dictation_recovery_title),
        detail =
            AppText.Resource(
                if (chatGone) R.string.dictation_unsaved_text else R.string.dictation_original_conversation,
            ),
        kind = TransientNoticeKind.Information,
    )
    return true
}
