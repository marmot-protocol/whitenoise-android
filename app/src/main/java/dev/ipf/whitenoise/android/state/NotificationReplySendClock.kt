package dev.ipf.whitenoise.android.state

import androidx.annotation.VisibleForTesting

/**
 * Wall clock for a notification reply's recovery boundary and send window. Production always reads the system
 * clock. A worker test steps it past the one-second window instead of waiting for the next real second per send.
 */
internal object NotificationReplySendClock {
    @Volatile
    @set:VisibleForTesting
    var nowMillis: () -> Long = System::currentTimeMillis
}
