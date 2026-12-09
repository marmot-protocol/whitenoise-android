package dev.ipf.whitenoise.android

import android.os.SystemClock

/** Polls [condition] on monotonic time, without Activity or Compose synchronization; true if it held in time. */
internal fun waitUntil(
    timeoutMillis: Long,
    pollMillis: Long = 50L,
    condition: () -> Boolean,
): Boolean {
    val deadline = SystemClock.elapsedRealtime() + timeoutMillis
    while (SystemClock.elapsedRealtime() < deadline) {
        if (condition()) return true
        SystemClock.sleep(pollMillis)
    }
    return condition()
}
