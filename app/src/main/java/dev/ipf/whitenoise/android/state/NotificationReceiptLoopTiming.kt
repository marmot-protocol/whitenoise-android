package dev.ipf.whitenoise.android.state

import androidx.annotation.VisibleForTesting

/**
 * Real-time delays of the runtime event receipt loop and the card reconciliation it requests. Production never
 * changes them. A test that proves a reopen, retry or follow-up shortens them instead of waiting whole seconds.
 */
internal object NotificationReceiptLoopTiming {
    /** The first wait before a closed or failed event stream is opened again; it doubles up to a minute. */
    @Volatile
    @set:VisibleForTesting
    var streamRetryInitialBackoffMillis: Long = 1_000L

    /** The first wait before an unreadable reconciliation state is read again; it doubles per attempt. */
    @Volatile
    @set:VisibleForTesting
    var reconciliationRetryMillis: Long = 1_000L

    /** How long a read-state worker stays quiet before its final follow-up pass. */
    @Volatile
    @set:VisibleForTesting
    var readReconcileFollowUpMillis: Long = 1_000L
}
