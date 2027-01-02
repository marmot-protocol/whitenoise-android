package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicBoolean

/** Holds a single native route read until the receipt's original profile has lost selection. */
internal class PausedPredecessorRead(
    private val fails: Boolean,
) {
    val armed = AtomicBoolean(false)
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    /** Suspends the first armed lookup at the account change. */
    fun onRead() {
        if (armed.compareAndSet(true, false)) {
            started.complete(Unit)
            runBlocking { withTimeout(12_000L) { release.await() } }
        }
        if (fails) error("predecessor read unavailable")
    }
}
