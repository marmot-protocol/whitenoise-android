package dev.ipf.whitenoise.android.media.sandbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Hang guard for admission threads; a starved CI fork can leave a thread unscheduled for seconds. A test that is
 * not about a deadline derives every timeout it hands [AnimationAdmission] from this guard, so a stall cannot
 * expire a production budget first.
 */
internal const val ADMISSION_HANG_GUARD_MS = 30_000L

/**
 * Returns once [thread] is parked inside [AnimationAdmission]'s [method], such as `awaitDecorativeUntil` or
 * `acquireUntil`. Matching the frame rejects a thread that is still parked in a test latch, and a thread that
 * returned or threw fails at once instead of waiting out the hang guard.
 */
internal fun awaitAdmissionWait(
    thread: Thread,
    method: String,
) {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ADMISSION_HANG_GUARD_MS)
    while (!thread.isParkedIn(method)) {
        check(thread.isAlive) { "${thread.name} ended before it waited in AnimationAdmission.$method" }
        check(System.nanoTime() < deadline) { "${thread.name} never waited in AnimationAdmission.$method" }
        LockSupport.parkNanos(POLL_NANOS)
    }
}

/** True when the thread is parked and a stack sample between two state reads shows `AnimationAdmission.[method]`. */
private fun Thread.isParkedIn(method: String): Boolean {
    if (!isParked()) return false
    val inMethod =
        stackTrace.any { it.className == AnimationAdmission::class.java.name && it.methodName == method }
    // The stack is a separate sample; require the thread to still be parked after it.
    return inMethod && isParked()
}

/** WAITING or TIMED_WAITING; a BLOCKED thread is still entering the monitor, so it does not count. */
private fun Thread.isParked(): Boolean = state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING

private const val POLL_NANOS = 1_000_000L
