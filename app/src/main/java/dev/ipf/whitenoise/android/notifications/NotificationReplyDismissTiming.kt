package dev.ipf.whitenoise.android.notifications

import androidx.annotation.VisibleForTesting

/**
 * Real-time waits while a replied card is restored or dismissed. Production never changes them, and the goAsync
 * budget is always computed from the constants. A worker test shortens them instead of sleeping on every reply.
 */
internal object NotificationReplyDismissTiming {
    /** The pause between looks for a replied card that is not in the active set yet. */
    @Volatile
    @set:VisibleForTesting
    var retryDelayMillis: Long = REPLY_DISMISS_RETRY_DELAY_MS

    /** How long a re-posted replied card is left for the system to clear its direct-reply extension. */
    @Volatile
    @set:VisibleForTesting
    var settleMillis: Long = REPLY_DISMISS_SETTLE_MS

    /** Wall-clock source used to snapshot the sibling-dismissal baseline before post-send cleanup. */
    @Volatile
    @set:VisibleForTesting
    var nowMillis: () -> Long = System::currentTimeMillis
}
