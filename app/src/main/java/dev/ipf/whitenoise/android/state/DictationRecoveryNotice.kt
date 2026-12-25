package dev.ipf.whitenoise.android.state

import android.content.Context
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget
import dev.ipf.whitenoise.android.audio.notifyDictationNotSent

/** False while another app or App Lock covers this one, so nobody could read a notice before it disappears. */
internal val AppConversationDictationHost.dictationNoticeReadable: Boolean
    get() = appInForeground && !appLockScreenVisible && !appLockEvaluationPending

/**
 * Says that a dictated message was not sent. [cause] is spoken by accessibility services. Outside the app a
 * notification says it too, because the person who tapped Send on the card sees no notice of ours there.
 */
internal fun AppConversationDictationHost.presentDictationSendBlocked(
    context: Context,
    cause: AppText?,
) {
    notices.publishDictationSendBlocked(cause)
    if (!dictationNoticeReadable) notifyDictationNotSent(context)
}

/**
 * Tells someone who is looking at another part of the app that a recording waits for Retry or Discard. The chat of
 * [target] shows that itself. Returns false while the app is not in front, so it can be said on the next return.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun AppConversationDictationHost.presentDictationRecoveryElsewhere(
    target: ConversationDictationTarget,
): Boolean {
    if (!dictationNoticeReadable) return false
    if (newestMatchingController(target.accountRef, target.groupIdHex) == null) {
        notices.publish(
            title = AppText.Resource(R.string.dictation_recovery_title),
            detail = AppText.Resource(R.string.dictation_original_conversation),
            kind = TransientNoticeKind.Information,
        )
    }
    return true
}
