package dev.ipf.whitenoise.android.audio

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/** Hang guard for tests that coordinate real production threads; not a timing assumption. */
private const val HANG_GUARD_SECONDS = 60L

internal fun CountDownLatch.awaitSignal(message: String = "signal never arrived") {
    check(await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)) { message }
}

/** Waits for a real production thread to reach [predicate], failing only after the hang guard. */
internal fun awaitCondition(
    message: String = "condition never held",
    predicate: () -> Boolean,
) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_GUARD_SECONDS)
    while (!predicate()) {
        check(System.nanoTime() < deadline) { message }
        LockSupport.parkNanos(POLL_NANOS)
    }
}

private const val POLL_NANOS = 1_000_000L

/** True when the latch opens within the hang guard; for fakes that record a missed release instead of failing. */
internal fun CountDownLatch.opensWithinHangGuard(): Boolean = await(HANG_GUARD_SECONDS, TimeUnit.SECONDS)

/** Waits until [thread] blocks or parks, or [finished] opens; true when the thread is still held. */
internal fun heldUntilReleased(
    thread: Thread,
    finished: CountDownLatch,
): Boolean {
    awaitCondition {
        finished.count == 0L || thread.state == Thread.State.BLOCKED || thread.state == Thread.State.WAITING
    }
    return finished.count != 0L
}
