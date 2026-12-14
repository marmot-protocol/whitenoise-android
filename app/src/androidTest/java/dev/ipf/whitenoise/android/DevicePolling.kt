package dev.ipf.whitenoise.android

import android.app.Instrumentation
import android.os.ParcelFileDescriptor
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

/**
 * Executes a bounded fixture shell command, drains its descriptor, and returns its UTF-8 output.
 * Pass an explicit `--user` to user-scoped package manager queries so they inspect the test's profile.
 */
internal fun Instrumentation.runShellCommand(command: String): String =
    ParcelFileDescriptor
        .AutoCloseInputStream(uiAutomation.executeShellCommand(command))
        .use { output -> output.readBytes().toString(Charsets.UTF_8) }
