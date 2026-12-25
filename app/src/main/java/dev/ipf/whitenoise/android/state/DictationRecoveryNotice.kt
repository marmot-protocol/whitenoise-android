package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationTarget

/**
 * Tells someone who is looking at another part of the app that a recording waits for Retry or Discard. The chat of
 * [target] shows that itself. Returns false while the app is not in front, so it can be said on the next return.
 */
@Suppress("ktlint:standard:function-signature") // One line would pass 120 columns.
internal fun AppConversationDictationHost.presentDictationRecoveryElsewhere(
    target: ConversationDictationTarget,
): Boolean {
    if (!appInForeground || appLockScreenVisible || appLockEvaluationPending) return false
    if (newestMatchingController(target.accountRef, target.groupIdHex) == null) {
        notices.publish(
            title = AppText.Resource(R.string.dictation_recovery_title),
            detail = AppText.Resource(R.string.dictation_original_conversation),
            kind = TransientNoticeKind.Information,
        )
    }
    return true
}
