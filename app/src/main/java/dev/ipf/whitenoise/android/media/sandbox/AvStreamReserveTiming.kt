package dev.ipf.whitenoise.android.media.sandbox

import androidx.annotation.VisibleForTesting

/** How long a new [IsolatedAvStream] opener waits for the previous lane owner to retire; tests shorten it. */
internal object AvStreamReserveTiming {
    @Volatile
    @set:VisibleForTesting
    var deadlineMs: Long = AvStreamProtocol.CALL_DEADLINE_MS
}
